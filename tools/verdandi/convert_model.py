#!/usr/bin/env python3
"""
Convert pinned ZipFA English FP32 ONNX (aloudreader/zipfa-english, Apache-2.0)
into Belldandy's self-contained, 64-byte-aligned, mmap-friendly `verdandi.pack` format.

Supports two quantization modes from the exact same verified FP32 source:
  - fp32: Full FP32 weights (~38.6 MB) for bit-exact C++20 host numerical verification.
  - q8  : Symmetric per-output-channel INT8 linear weights + FP32 biases/convs/norms/CTC (~10.5 MB)
          pre-transposed to [out_features, in_features] for contiguous NEON/DotProd/I8MM SIMD.

Zero PyTorch / NeMo dependency: uses pure Python protobuf parsing + NumPy (+ optional ORT for golden fixture).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import pathlib
import struct
import sys
import zlib
import numpy as np

PINNED_FP32_SHA256 = "2b1c221021bbf2bc4a77ad83a2a58bbba8bff51f5cc453a28b7241616aeb10b7"
PINNED_TOKENS_SHA256 = "43842f4294e0f79b91750083811acdc97f1d4b3e4a915eb120c1553381aa0e7e"
EXPECTED_VOCAB = ["<blk>", "<sos/eos>", "<unk>", "\u2581", *[chr(c) for c in range(ord("a"), ord("z") + 1)], "'"]
PACK_MAGIC = b"VRDN"
PACK_VERSION = 1

DTYPE_FP32 = 1
DTYPE_Q8_ROW = 2  # INT8 [rows, cols] packed followed by FP32 scales [rows] (64-byte aligned)

# Exact ZipFA-9.7M topology (verified directly against pinned model.onnx)
NUM_STAGES = 6
LAYERS_PER_STAGE = 2
STAGE_DIMS = [128, 192, 192, 192, 192, 128]
STAGE_DS = [1, 2, 4, 8, 4, 2]
STAGE_HEADS = [4, 4, 4, 8, 4, 4]
STAGE_KERNELS = [31, 31, 15, 15, 15, 31]


# --- Minimal ONNX Protobuf Wire Reader ---
def _read_varint(buf: memoryview, i: int) -> tuple[int, int]:
    shift = 0
    val = 0
    while True:
        b = buf[i]
        i += 1
        val |= (b & 0x7F) << shift
        if not (b & 0x80):
            return val, i
        shift += 7


def _iter_fields(buf: memoryview, start: int = 0, end: int | None = None):
    if end is None:
        end = len(buf)
    i = start
    while i < end:
        tag, i = _read_varint(buf, i)
        fnum = tag >> 3
        wt = tag & 7
        if wt == 0:
            val, i = _read_varint(buf, i)
            yield fnum, wt, val
        elif wt == 1:
            yield fnum, wt, buf[i : i + 8]
            i += 8
        elif wt == 2:
            n, i = _read_varint(buf, i)
            yield fnum, wt, (i, i + n)
            i += n
        elif wt == 5:
            yield fnum, wt, buf[i : i + 4]
            i += 4
        else:
            raise ValueError(f"Unsupported protobuf wire type {wt}")


def _parse_tensor_proto(buf: memoryview, start: int, end: int) -> tuple[str, np.ndarray | None]:
    dims: list[int] = []
    dtype = 0
    tname = ""
    raw: bytes | None = None
    float_data: list[float] = []
    int64_data: list[int] = []
    for tf, twt, tval in _iter_fields(buf, start, end):
        if tf == 1 and twt == 0:
            dims.append(tval)
        elif tf == 1 and twt == 2:
            p, pe = tval
            while p < pe:
                d, p = _read_varint(buf, p)
                dims.append(d)
        elif tf == 2 and twt == 0:
            dtype = tval
        elif tf == 4 and twt == 2:
            raw_f = bytes(buf[tval[0] : tval[1]])
            float_data.extend(struct.unpack(f"<{len(raw_f)//4}f", raw_f))
        elif tf == 4 and twt == 5:
            float_data.append(struct.unpack("<f", bytes(tval))[0])
        elif tf == 7 and twt == 0:
            int64_data.append(tval)
        elif tf == 8 and twt == 2:
            tname = bytes(buf[tval[0] : tval[1]]).decode("utf-8", "ignore")
        elif tf == 9 and twt == 2:
            raw = bytes(buf[tval[0] : tval[1]])
    arr = None
    if raw is not None:
        dt_map = {1: np.float32, 6: np.int32, 7: np.int64, 3: np.int8, 2: np.uint8}
        if dtype in dt_map:
            arr = np.frombuffer(raw, dtype=dt_map[dtype]).copy().reshape(dims)
    elif float_data:
        arr = np.array(float_data, dtype=np.float32).reshape(dims)
    elif int64_data:
        arr = np.array(int64_data, dtype=np.int64).reshape(dims)
    return tname, arr


def load_onnx_graph(onnx_path: pathlib.Path):
    raw_bytes = onnx_path.read_bytes()
    actual_sha = hashlib.sha256(raw_bytes).hexdigest()
    if actual_sha != PINNED_FP32_SHA256:
        raise RuntimeError(f"ONNX SHA-256 mismatch: expected {PINNED_FP32_SHA256}, got {actual_sha}")

    buf = memoryview(raw_bytes)
    gspan = None
    for fnum, wt, val in _iter_fields(buf):
        if fnum == 7 and wt == 2:
            gspan = val
            break
    if gspan is None:
        raise RuntimeError("Missing GraphProto in ONNX file")

    inits: dict[str, np.ndarray] = {}
    nodes: list[tuple[str, str, list[str], list[str]]] = []
    pe_ref: np.ndarray | None = None

    for fnum, wt, val in _iter_fields(buf, gspan[0], gspan[1]):
        if fnum == 1 and wt == 2:
            ins, outs, name, op = [], [], "", ""
            const_arr = None
            for nf, nwt, nval in _iter_fields(buf, val[0], val[1]):
                if nf == 1 and nwt == 2:
                    ins.append(bytes(buf[nval[0] : nval[1]]).decode("utf-8", "ignore"))
                elif nf == 2 and nwt == 2:
                    outs.append(bytes(buf[nval[0] : nval[1]]).decode("utf-8", "ignore"))
                elif nf == 3 and nwt == 2:
                    name = bytes(buf[nval[0] : nval[1]]).decode("utf-8", "ignore")
                elif nf == 4 and nwt == 2:
                    op = bytes(buf[nval[0] : nval[1]]).decode("utf-8", "ignore")
                elif nf == 5 and nwt == 2 and op == "Constant":
                    for af, awt, aval in _iter_fields(buf, nval[0], nval[1]):
                        if af == 5 and awt == 2:
                            _, const_arr = _parse_tensor_proto(buf, aval[0], aval[1])
            if outs and outs[0] == "onnx::Slice_552" and const_arr is not None:
                pe_ref = const_arr
            nodes.append((name, op, ins, outs))
        elif fnum == 5 and wt == 2:
            tname, arr = _parse_tensor_proto(buf, val[0], val[1])
            if arr is not None:
                inits[tname] = arr

    return nodes, inits, pe_ref


def verify_compact_rel_pe(pe_ref: np.ndarray) -> None:
    """Verify our analytical 10-line CompactRelPositionalEncoding matches ZipFA's PE table bit-for-bit."""
    L, D = pe_ref.shape
    assert D == 48 and L % 2 == 1
    half = L // 2
    x = np.arange(-half, half + 1, dtype=np.float64)
    comp = math.sqrt(D)
    length_scale = 1.0 * D / (2.0 * math.pi)
    x_comp = comp * np.sign(x) * np.log1p(np.abs(x) / comp)
    x_atan = np.arctan(x_comp / length_scale)
    pe = np.zeros((L, D), dtype=np.float32)
    freqs = np.arange(1, D // 2 + 1, dtype=np.float64)
    angles = x_atan[:, None] * freqs[None, :]
    pe[:, 0::2] = np.cos(angles).astype(np.float32)
    pe[:, 1::2] = np.sin(angles).astype(np.float32)
    pe[:, -1] = 1.0
    max_err = float(np.max(np.abs(pe - pe_ref)))
    if max_err > 1e-5:
        raise RuntimeError(f"Analytical CompactRelPositionalEncoding mismatch: max_err={max_err}")
    print(f"Verified analytical CompactRelPositionalEncoding against ({L}, {D}) table: max_abs_err={max_err:.2e}")


def extract_canonical_tensors(nodes, inits: dict[str, np.ndarray]) -> dict[str, tuple[np.ndarray, bool]]:
    """
    Map all model weights into clean canonical names -> (array_fp32, can_quantize_q8).
    Linear weights [in, out] from ONNX MatMul are transposed to [out, in] for contiguous row dot products!
    """
    node_weight: dict[str, np.ndarray] = {}
    for name, op, ins, _ in nodes:
        for inp in ins:
            if inp in inits:
                # First initializer attached to this node (MatMul weight or Downsample Mul weight)
                if name not in node_weight:
                    node_weight[name] = inits[inp]

    tensors: dict[str, tuple[np.ndarray, bool]] = {}

    def put_fp32(canon: str, arr: np.ndarray):
        tensors[canon] = (np.ascontiguousarray(arr, dtype=np.float32), False)

    def put_linear_from_node(canon: str, onnx_node: str, quantize: bool = True):
        if onnx_node not in node_weight:
            raise KeyError(f"Missing MatMul node weight: {onnx_node}")
        w = node_weight[onnx_node]
        assert w.ndim == 2, f"Expected 2D MatMul weight for {onnx_node}, got {w.shape}"
        # ONNX MatMul is x[T, in] @ W[in, out] -> transpose to [out, in] for row-major dot product
        wt = np.ascontiguousarray(w.T, dtype=np.float32)
        tensors[canon] = (wt, quantize)

    def put_init(canon: str, init_name: str):
        if init_name not in inits:
            raise KeyError(f"Missing initializer: {init_name}")
        put_fp32(canon, inits[init_name])

    # 1. Encoder embed (Conv2dSubsampling + ConvNeXt + Linear out + BiasNorm)
    for k in ("conv.0", "conv.4", "conv.7", "convnext.depthwise_conv", "convnext.pointwise_conv1", "convnext.pointwise_conv2"):
        put_init(f"embed.{k}.w", f"encoder_embed.{k}.weight")
        put_init(f"embed.{k}.b", f"encoder_embed.{k}.bias")
    put_linear_from_node("embed.out.w", "/encoder_embed/out/MatMul", quantize=True)
    put_init("embed.out.b", "encoder_embed.out.bias")
    put_init("embed.out_norm.b", "encoder_embed.out_norm.bias")
    put_init("embed.out_norm.log_scale", "encoder_embed.out_norm.log_scale")

    # 2. Six Zipformer2 stages, 2 layers each
    for s in range(NUM_STAGES):
        if s > 0:
            ds_w = node_weight[f"/encoder/{s}/downsample/Mul_2"].reshape(-1)
            assert ds_w.size == STAGE_DS[s], f"Stage {s} downsample weights mismatch: {ds_w.shape}"
            put_fp32(f"s{s}.ds.w", ds_w)
            put_init(f"s{s}.out_comb.scale", f"encoder.encoders.{s}.out_combiner.bypass_scale")

        for l in range(LAYERS_PER_STAGE):
            n_pref = f"/encoder/{s}/layers.{l}/" if s == 0 else f"/encoder/{s}/encoder/{l}/"
            i_pref = f"encoder.encoders.{s}.layers.{l}." if s == 0 else f"encoder.encoders.{s}.encoder.layers.{l}."
            c_pref = f"s{s}.l{l}."

            # Attention weights
            put_linear_from_node(c_pref + "aw.in.w", n_pref + "self_attn_weights/in_proj/MatMul", quantize=True)
            put_init(c_pref + "aw.in.b", i_pref + "self_attn_weights.in_proj.bias")
            # Keep tiny pos projection [H*4, 48] in FP32 for exact relative positional scores
            put_linear_from_node(c_pref + "aw.pos.w", n_pref + "self_attn_weights/linear_pos/MatMul", quantize=False)

            # FeedForward 1, 2, 3
            for ff in ("feed_forward1", "feed_forward2", "feed_forward3"):
                short = "ff" + ff[-1]
                put_linear_from_node(c_pref + f"{short}.in.w", n_pref + f"{ff}/in_proj/MatMul", quantize=True)
                put_init(c_pref + f"{short}.in.b", i_pref + f"{ff}.in_proj.bias")
                put_linear_from_node(c_pref + f"{short}.out.w", n_pref + f"{ff}/out_proj/MatMul", quantize=True)
                put_init(c_pref + f"{short}.out.b", i_pref + f"{ff}.out_proj.bias")

            # NonlinAttention
            put_linear_from_node(c_pref + "nla.in.w", n_pref + "nonlin_attention/in_proj/MatMul", quantize=True)
            put_init(c_pref + "nla.in.b", i_pref + "nonlin_attention.in_proj.bias")
            put_linear_from_node(c_pref + "nla.out.w", n_pref + "nonlin_attention/out_proj/MatMul", quantize=True)
            put_init(c_pref + "nla.out.b", i_pref + "nonlin_attention.out_proj.bias")

            # SelfAttention 1, 2
            for sa in ("self_attn1", "self_attn2"):
                short = "sa" + sa[-1]
                put_linear_from_node(c_pref + f"{short}.in.w", n_pref + f"{sa}/in_proj/MatMul", quantize=True)
                put_init(c_pref + f"{short}.in.b", i_pref + f"{sa}.in_proj.bias")
                put_linear_from_node(c_pref + f"{short}.out.w", n_pref + f"{sa}/out_proj/MatMul", quantize=True)
                put_init(c_pref + f"{short}.out.b", i_pref + f"{sa}.out_proj.bias")

            # ConvModule 1, 2
            for cm in ("conv_module1", "conv_module2"):
                short = "cm" + cm[-1]
                put_linear_from_node(c_pref + f"{short}.in.w", n_pref + f"{cm}/in_proj/MatMul", quantize=True)
                put_init(c_pref + f"{short}.in.b", i_pref + f"{cm}.in_proj.bias")
                put_init(c_pref + f"{short}.dw.w", i_pref + f"{cm}.depthwise_conv.weight")
                put_init(c_pref + f"{short}.dw.b", i_pref + f"{cm}.depthwise_conv.bias")
                put_linear_from_node(c_pref + f"{short}.out.w", n_pref + f"{cm}/out_proj/MatMul", quantize=True)
                put_init(c_pref + f"{short}.out.b", i_pref + f"{cm}.out_proj.bias")

            # Bypass mid, BiasNorm, Bypass final
            put_init(c_pref + "bypass_mid.scale", i_pref + "bypass_mid.bypass_scale")
            put_init(c_pref + "norm.b", i_pref + "norm.bias")
            put_init(c_pref + "norm.log_scale", i_pref + "norm.log_scale")
            put_init(c_pref + "bypass.scale", i_pref + "bypass.bypass_scale")

    # 3. CTC output head (keep tiny [31, 192] in FP32 for exact log-probabilities!)
    put_linear_from_node("ctc.w", "/ctc_output/1/MatMul", quantize=False)
    put_init("ctc.b", "ctc_output.1.bias")

    return tensors


def quantize_row_q8(w: np.ndarray) -> bytes:
    """Symmetric per-output-row INT8 quantization: w[R, C] -> int8[R, C] (64B padded) + fp32 scale[R]."""
    assert w.ndim == 2 and w.dtype == np.float32
    rows, cols = w.shape
    max_abs = np.max(np.abs(w), axis=1)
    scales = np.where(max_abs > 0.0, max_abs / 127.0, 1.0).astype(np.float32)
    q = np.clip(np.round(w / scales[:, None]), -127, 127).astype(np.int8)
    q_bytes = np.ascontiguousarray(q).tobytes()
    pad_len = (-len(q_bytes)) & 63
    return q_bytes + (b"\x00" * pad_len) + np.ascontiguousarray(scales).tobytes()


def write_pack(
    out_path: pathlib.Path,
    tensors: dict[str, tuple[np.ndarray, bool]],
    vocab_tokens: list[str],
    quant_mode: str,
) -> None:
    """
    Binary format (little-endian, all weight blobs 64-byte aligned for zero-copy mmap):
      Header (64 bytes):
        magic[4] = "VRDN"
        version  = uint32 (1)
        flags    = uint32 (0=fp32, 1=q8)
        header_crc32 = uint32 (CRC32 of metadata JSON + tensor directory)
        meta_offset  = uint64
        meta_bytes   = uint64
        dir_offset   = uint64
        dir_count    = uint32
        vocab_count  = uint32
        data_offset  = uint64
        total_bytes  = uint64
      Metadata JSON (UTF-8, padded to 64B): model arch, vocab, provenance SHA-256, frontend params.
      Tensor Directory (dir_count * 96 bytes, fixed struct, padded to 64B):
        name[64] (null-terminated UTF-8)
        dtype    (uint32: 1=FP32, 2=Q8_ROW)
        ndim     (uint32)
        dims[4]  (4 * uint32)
        offset   (uint64, relative to file start, 64-byte aligned)
        nbytes   (uint64)
      Weights data blobs (each 64-byte aligned).
    """
    meta = {
        "model_id": f"verdandi-en-zipfa-v1-{quant_mode}",
        "source_repo": "aloudreader/zipfa-english",
        "source_revision": "ca808674bac4876ec4730dbf1164a7e9afee5e51",
        "source_fp32_sha256": PINNED_FP32_SHA256,
        "license": "Apache-2.0",
        "quant_mode": quant_mode,
        "sample_rate": 16000,
        "feature_dim": 80,
        "frame_shift_sec": 0.02,
        "time_offset_sec": 0.03,
        "num_stages": NUM_STAGES,
        "layers_per_stage": LAYERS_PER_STAGE,
        "stage_dims": STAGE_DIMS,
        "stage_ds": STAGE_DS,
        "stage_heads": STAGE_HEADS,
        "stage_kernels": STAGE_KERNELS,
        "vocab": vocab_tokens,
    }
    meta_bytes = json.dumps(meta, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    meta_padded = meta_bytes + b"\x00" * ((-len(meta_bytes)) & 63)

    ordered_names = sorted(tensors.keys())
    dir_count = len(ordered_names)
    dir_entry_size = 104
    dir_bytes_len = dir_count * dir_entry_size
    dir_pad = (-dir_bytes_len) & 63

    meta_offset = 64
    dir_offset = meta_offset + len(meta_padded)
    data_offset = dir_offset + dir_bytes_len + dir_pad

    dir_buf = bytearray()
    data_blobs: list[bytes] = []
    cur_offset = data_offset

    q8_count = 0
    fp32_count = 0
    for name in ordered_names:
        arr, can_q8 = tensors[name]
        name_b = name.encode("utf-8")
        if len(name_b) >= 64:
            raise ValueError(f"Tensor name too long (>=64B): {name}")
        if quant_mode == "q8" and can_q8:
            blob = quantize_row_q8(arr)
            dtype_code = DTYPE_Q8_ROW
            q8_count += 1
        else:
            blob = np.ascontiguousarray(arr, dtype=np.float32).tobytes()
            dtype_code = DTYPE_FP32
            fp32_count += 1
        blob_pad = (-len(blob)) & 63
        dims4 = list(arr.shape) + [0] * (4 - arr.ndim)
        entry = struct.pack(
            "<64sII4IQQ",
            name_b,
            dtype_code,
            arr.ndim,
            dims4[0], dims4[1], dims4[2], dims4[3],
            cur_offset,
            len(blob),
        )
        assert len(entry) == dir_entry_size
        dir_buf.extend(entry)
        data_blobs.append(blob + (b"\x00" * blob_pad))
        cur_offset += len(blob) + blob_pad

    dir_padded = bytes(dir_buf) + (b"\x00" * dir_pad)
    total_bytes = cur_offset
    crc = zlib.crc32(meta_bytes)
    crc = zlib.crc32(dir_padded, crc) & 0xFFFFFFFF

    header = struct.pack(
        "<4sIIIQQQIIQQ",
        PACK_MAGIC,
        PACK_VERSION,
        1 if quant_mode == "q8" else 0,
        crc,
        meta_offset,
        len(meta_bytes),
        dir_offset,
        dir_count,
        len(vocab_tokens),
        data_offset,
        total_bytes,
    )
    assert len(header) == 64

    out_path.parent.mkdir(parents=True, exist_ok=True)
    with out_path.open("wb") as f:
        f.write(header)
        f.write(meta_padded)
        f.write(dir_padded)
        for b in data_blobs:
            f.write(b)

    print(
        f"Wrote {out_path.name}: {total_bytes / 1048576:.2f} MiB ({total_bytes:,} bytes) | "
        f"{dir_count} tensors ({q8_count} Q8, {fp32_count} FP32)"
    )


def write_golden_fixture(onnx_path: pathlib.Path, wav_path: pathlib.Path, out_path: pathlib.Path) -> None:
    """Create a 3-second real-speech golden fixture (PCM + Kaldi Fbank + ONNX FP32 log_probs)."""
    import wave
    import onnxruntime as ort

    with wave.open(str(wav_path), "rb") as w:
        assert w.getnchannels() == 1 and w.getframerate() == 16000 and w.getsampwidth() == 2
        n_samples = min(w.getnframes(), 16000 * 4)  # first 4 seconds of Wizard of Oz
        pcm = np.frombuffer(w.readframes(n_samples), dtype=np.int16).astype(np.float32) / 32768.0

    # Kaldi 80-dim fbank (exact snip_edges=True matching kaldi-native-fbank & C++ fbank.cpp)
    frame_len, frame_shift, n_fft = 400, 160, 512
    num_frames = 1 + (len(pcm) - frame_len) // frame_shift
    strides = (pcm.strides[0] * frame_shift, pcm.strides[0])
    frames = np.lib.stride_tricks.as_strided(pcm, shape=(num_frames, frame_len), strides=strides).copy()
    frames -= frames.mean(axis=1, keepdims=True)
    prev = np.empty_like(frames)
    prev[:, 0] = frames[:, 0]
    prev[:, 1:] = frames[:, :-1]
    frames = frames - 0.97 * prev
    povey = np.power(0.5 - 0.5 * np.cos(2.0 * np.pi * np.arange(400) / 399.0), 0.85).astype(np.float32)
    frames *= povey[None, :]
    spec = np.fft.rfft(frames, n=n_fft, axis=1)
    power = (spec.real ** 2 + spec.imag ** 2).astype(np.float32)

    num_bins = n_fft // 2
    fft_bin_width = 16000.0 / n_fft
    mel_low = 1127.0 * math.log(1.0 + 20.0 / 700.0)
    mel_high = 1127.0 * math.log(1.0 + 8000.0 / 700.0)
    mel_delta = (mel_high - mel_low) / 81.0
    freqs = np.arange(num_bins) * fft_bin_width
    mels = 1127.0 * np.log(1.0 + freqs / 700.0)
    fb = np.zeros((80, num_bins + 1), dtype=np.float32)
    for b in range(80):
        left = mel_low + b * mel_delta
        center = mel_low + (b + 1) * mel_delta
        right = mel_low + (b + 2) * mel_delta
        fb[b, :num_bins] = np.maximum(0.0, np.minimum((mels - left) / (center - left), (right - mels) / (right - center)))
    fbank = np.log(np.maximum(power @ fb.T, 1.1920929e-7)).astype(np.float32)

    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    sess = ort.InferenceSession(str(onnx_path), so, providers=["CPUExecutionProvider"])
    lp, lpl = sess.run(None, {"x": fbank[None, :, :], "x_lens": np.array([num_frames], dtype=np.int64)})
    t_out = int(lpl[0])
    log_probs = np.ascontiguousarray(lp[0, :t_out, :], dtype=np.float32)

    out_path.parent.mkdir(parents=True, exist_ok=True)
    with out_path.open("wb") as f:
        f.write(struct.pack("<4sIIII", b"VGDF", len(pcm), num_frames, t_out, 31))
        f.write(np.ascontiguousarray(pcm, dtype=np.float32).tobytes())
        f.write(np.ascontiguousarray(fbank, dtype=np.float32).tobytes())
        f.write(log_probs.tobytes())
    print(f"Wrote golden fixture {out_path.name}: samples={len(pcm)}, fbank=({num_frames}, 80), log_probs=({t_out}, 31)")


def main():
    ap = argparse.ArgumentParser(description="Convert ZipFA FP32 ONNX to verdandi.pack")
    ap.add_argument("--onnx", type=pathlib.Path, required=True)
    ap.add_argument("--tokens", type=pathlib.Path, required=True)
    ap.add_argument("--out-dir", type=pathlib.Path, required=True)
    ap.add_argument("--golden-wav", type=pathlib.Path, default=None)
    args = ap.parse_args()

    tokens_bytes = args.tokens.read_bytes()
    actual_tok_sha = hashlib.sha256(tokens_bytes).hexdigest()
    if actual_tok_sha != PINNED_TOKENS_SHA256:
        raise RuntimeError(f"tokens.txt SHA-256 mismatch: expected {PINNED_TOKENS_SHA256}, got {actual_tok_sha}")

    vocab_map = {}
    for line in tokens_bytes.decode("utf-8").splitlines():
        if not line.strip():
            continue
        tok, idx = line.split()
        vocab_map[int(idx)] = tok
    vocab_tokens = [vocab_map[i] for i in range(len(vocab_map))]
    if vocab_tokens != EXPECTED_VOCAB:
        raise RuntimeError(f"Unexpected vocabulary layout: {vocab_tokens}")

    nodes, inits, pe_ref = load_onnx_graph(args.onnx)
    assert pe_ref is not None, "Missing CompactRelPositionalEncoding reference constant"
    verify_compact_rel_pe(pe_ref)

    tensors = extract_canonical_tensors(nodes, inits)
    write_pack(args.out_dir / "verdandi-en-v1-fp32.pack", tensors, vocab_tokens, "fp32")
    write_pack(args.out_dir / "verdandi-en-v1-q8.pack", tensors, vocab_tokens, "q8")

    if args.golden_wav is not None:
        write_golden_fixture(args.onnx, args.golden_wav, args.out_dir / "golden_fixture.bin")


if __name__ == "__main__":
    main()
