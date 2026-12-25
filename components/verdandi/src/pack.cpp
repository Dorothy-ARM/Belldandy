#include "pack.h"

#include <array>
#include <cstring>
#include <stdexcept>

#if defined(_WIN32)
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#else
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

namespace verdandi {

namespace {

const std::array<uint32_t, 256>& crc32_table() {
    static const std::array<uint32_t, 256> table = []() {
        std::array<uint32_t, 256> t{};
        for (uint32_t i = 0; i < 256; ++i) {
            uint32_t c = i;
            for (int k = 0; k < 8; ++k) {
                c = (c & 1U) ? (0xEDB88320U ^ (c >> 1)) : (c >> 1);
            }
            t[i] = c;
        }
        return t;
    }();
    return table;
}

uint32_t crc32_update(uint32_t crc, const uint8_t* data, size_t len) {
    const auto& table = crc32_table();
    uint32_t c = ~crc;
    for (size_t i = 0; i < len; ++i) {
        c = table[(c ^ data[i]) & 0xFFU] ^ (c >> 8);
    }
    return ~c;
}

template <typename T>
T read_le(const uint8_t* p) {
    T val;
    std::memcpy(&val, p, sizeof(T));
    return val;
}

// Minimal extractor for the `"vocab":[...]` JSON array inside metadata JSON.
bool parse_vocab_from_metadata(const std::string& json, std::vector<std::string>& out) {
    out.clear();
    const std::string key = "\"vocab\":[";
    size_t pos = json.find(key);
    if (pos == std::string::npos) return false;
    pos += key.size();
    while (pos < json.size()) {
        while (pos < json.size() && (json[pos] == ' ' || json[pos] == ',' || json[pos] == '\n' || json[pos] == '\r')) {
            ++pos;
        }
        if (pos >= json.size() || json[pos] == ']') break;
        if (json[pos] != '"') return false;
        ++pos;
        std::string tok;
        while (pos < json.size() && json[pos] != '"') {
            if (json[pos] == '\\' && pos + 1 < json.size()) {
                ++pos;
                char esc = json[pos];
                if (esc == 'u' && pos + 4 < json.size()) {
                    unsigned int cp = 0;
                    for (int k = 1; k <= 4; ++k) {
                        char h = json[pos + k];
                        cp <<= 4;
                        if (h >= '0' && h <= '9') cp |= static_cast<unsigned int>(h - '0');
                        else if (h >= 'a' && h <= 'f') cp |= static_cast<unsigned int>(h - 'a' + 10);
                        else if (h >= 'A' && h <= 'F') cp |= static_cast<unsigned int>(h - 'A' + 10);
                    }
                    pos += 4;
                    if (cp < 0x80) {
                        tok.push_back(static_cast<char>(cp));
                    } else if (cp < 0x800) {
                        tok.push_back(static_cast<char>(0xC0 | (cp >> 6)));
                        tok.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
                    } else {
                        tok.push_back(static_cast<char>(0xE0 | (cp >> 12)));
                        tok.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
                        tok.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
                    }
                } else {
                    tok.push_back(esc);
                }
            } else {
                tok.push_back(json[pos]);
            }
            ++pos;
        }
        if (pos >= json.size() || json[pos] != '"') return false;
        ++pos;
        out.push_back(std::move(tok));
    }
    return !out.empty();
}

}  // namespace

PackFile::~PackFile() {
    close();
}

void PackFile::close() {
#if defined(_WIN32)
    if (mapped_ != nullptr) {
        UnmapViewOfFile(mapped_);
        mapped_ = nullptr;
    }
    if (os_handle2_ != nullptr) {
        CloseHandle(static_cast<HANDLE>(os_handle2_));
        os_handle2_ = nullptr;
    }
    if (os_handle1_ != nullptr) {
        CloseHandle(static_cast<HANDLE>(os_handle1_));
        os_handle1_ = nullptr;
    }
#else
    if (mapped_ != nullptr) {
        munmap(const_cast<uint8_t*>(mapped_), static_cast<size_t>(mapped_size_));
        mapped_ = nullptr;
    }
    if (os_fd_ >= 0) {
        ::close(os_fd_);
        os_fd_ = -1;
    }
#endif
    mapped_size_ = 0;
    tensors_.clear();
    vocab_.clear();
    metadata_json_.clear();
    quantized_ = false;
}

bool PackFile::open(const std::string& path, std::string& error_out) {
    close();
#if defined(_WIN32)
    HANDLE hFile = CreateFileA(
        path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (hFile == INVALID_HANDLE_VALUE) {
        error_out = "Cannot open pack file: " + path;
        return false;
    }
    LARGE_INTEGER fsize;
    if (!GetFileSizeEx(hFile, &fsize) || fsize.QuadPart < 64) {
        CloseHandle(hFile);
        error_out = "Pack file is too small or unreadable: " + path;
        return false;
    }
    HANDLE hMap = CreateFileMappingA(hFile, nullptr, PAGE_READONLY, 0, 0, nullptr);
    if (hMap == nullptr) {
        CloseHandle(hFile);
        error_out = "CreateFileMapping failed for: " + path;
        return false;
    }
    void* view = MapViewOfFile(hMap, FILE_MAP_READ, 0, 0, 0);
    if (view == nullptr) {
        CloseHandle(hMap);
        CloseHandle(hFile);
        error_out = "MapViewOfFile failed for: " + path;
        return false;
    }
    os_handle1_ = hFile;
    os_handle2_ = hMap;
    mapped_ = static_cast<const uint8_t*>(view);
    mapped_size_ = static_cast<uint64_t>(fsize.QuadPart);
#else
    int fd = ::open(path.c_str(), O_RDONLY);
    if (fd < 0) {
        error_out = "Cannot open pack file: " + path;
        return false;
    }
    struct stat st {};
    if (fstat(fd, &st) != 0 || st.st_size < 64) {
        ::close(fd);
        error_out = "Pack file is too small or unreadable: " + path;
        return false;
    }
    void* view = mmap(nullptr, static_cast<size_t>(st.st_size), PROT_READ, MAP_PRIVATE, fd, 0);
    if (view == MAP_FAILED) {
        ::close(fd);
        error_out = "mmap failed for: " + path;
        return false;
    }
    os_fd_ = fd;
    mapped_ = static_cast<const uint8_t*>(view);
    mapped_size_ = static_cast<uint64_t>(st.st_size);
#endif

    // Validate 64-byte header
    if (std::memcmp(mapped_, "VRDN", 4) != 0) {
        close();
        error_out = "Invalid Verdandi pack magic";
        return false;
    }
    const uint32_t version = read_le<uint32_t>(mapped_ + 4);
    const uint32_t flags = read_le<uint32_t>(mapped_ + 8);
    const uint32_t expected_crc = read_le<uint32_t>(mapped_ + 12);
    const uint64_t meta_offset = read_le<uint64_t>(mapped_ + 16);
    const uint64_t meta_bytes = read_le<uint64_t>(mapped_ + 24);
    const uint64_t dir_offset = read_le<uint64_t>(mapped_ + 32);
    const uint32_t dir_count = read_le<uint32_t>(mapped_ + 40);
    const uint32_t vocab_count = read_le<uint32_t>(mapped_ + 44);
    const uint64_t data_offset = read_le<uint64_t>(mapped_ + 48);
    const uint64_t total_bytes = read_le<uint64_t>(mapped_ + 56);

    if (version != kPackVersion) {
        close();
        error_out = "Unsupported Verdandi pack version: " + std::to_string(version);
        return false;
    }
    if (total_bytes != mapped_size_ ||
        meta_offset < 64ULL || meta_offset > mapped_size_ ||
        meta_bytes > mapped_size_ - meta_offset ||
        dir_offset < meta_offset + meta_bytes || dir_offset > mapped_size_ ||
        data_offset < dir_offset || data_offset > mapped_size_) {
        close();
        error_out = "Corrupted Verdandi pack header bounds";
        return false;
    }

    constexpr uint64_t kEntrySize = 104;
    if (dir_count > (data_offset - dir_offset) / kEntrySize) {
        close();
        error_out = "Corrupted Verdandi pack tensor directory count";
        return false;
    }
    const uint64_t dir_raw_len = static_cast<uint64_t>(dir_count) * kEntrySize;
    const uint64_t dir_padded_len = (dir_raw_len + 63ULL) & ~63ULL;
    if (dir_padded_len > data_offset - dir_offset) {
        close();
        error_out = "Corrupted Verdandi pack tensor directory bounds";
        return false;
    }

    uint32_t actual_crc = crc32_update(0U, mapped_ + meta_offset, static_cast<size_t>(meta_bytes));
    actual_crc = crc32_update(actual_crc, mapped_ + dir_offset, static_cast<size_t>(dir_padded_len));
    if (actual_crc != expected_crc) {
        close();
        error_out = "Verdandi pack header CRC32 mismatch";
        return false;
    }

    quantized_ = (flags & 1U) != 0U;
    metadata_json_.assign(reinterpret_cast<const char*>(mapped_ + meta_offset), static_cast<size_t>(meta_bytes));
    if (!parse_vocab_from_metadata(metadata_json_, vocab_) || vocab_.size() != vocab_count) {
        close();
        error_out = "Failed to parse vocabulary from Verdandi pack metadata";
        return false;
    }

    tensors_.reserve(dir_count);
    for (uint32_t i = 0; i < dir_count; ++i) {
        const uint8_t* ep = mapped_ + dir_offset + static_cast<uint64_t>(i) * kEntrySize;
        size_t name_len = 0;
        while (name_len < 64 && ep[name_len] != '\0') ++name_len;
        std::string name(reinterpret_cast<const char*>(ep), name_len);

        TensorView tv;
        tv.dtype = read_le<uint32_t>(ep + 64);
        tv.ndim = read_le<uint32_t>(ep + 68);
        for (int d = 0; d < 4; ++d) {
            tv.dims[d] = read_le<uint32_t>(ep + 72 + d * 4);
        }
        const uint64_t offset = read_le<uint64_t>(ep + 88);
        tv.nbytes = read_le<uint64_t>(ep + 96);
        if (tv.ndim < 1 || tv.ndim > 4 ||
            offset < data_offset || offset > mapped_size_ ||
            tv.nbytes > mapped_size_ - offset || (offset & 63ULL) != 0ULL) {
            close();
            error_out = "Corrupted tensor bounds for: " + name;
            return false;
        }
        uint64_t expected_bytes = 0;
        if (tv.dtype == kDtypeFp32) {
            uint64_t numel = 1;
            for (uint32_t d = 0; d < tv.ndim; ++d) {
                if (tv.dims[d] == 0 || numel > (UINT64_MAX / 4ULL) / tv.dims[d]) {
                    close();
                    error_out = "Invalid FP32 tensor dims for: " + name;
                    return false;
                }
                numel *= tv.dims[d];
            }
            expected_bytes = numel * 4ULL;
        } else if (tv.dtype == kDtypeQ8Row) {
            if (tv.ndim != 2 || tv.dims[0] == 0 || tv.dims[1] == 0) {
                close();
                error_out = "Invalid Q8 tensor dims for: " + name;
                return false;
            }
            const uint64_t r = tv.dims[0];
            const uint64_t c = tv.dims[1];
            if (r > (UINT64_MAX - 64ULL) / c) {
                close();
                error_out = "Q8 tensor size overflow for: " + name;
                return false;
            }
            const uint64_t q_bytes = r * c;
            const uint64_t aligned = (q_bytes + 63ULL) & ~63ULL;
            if (r > (UINT64_MAX - aligned) / 4ULL) {
                close();
                error_out = "Q8 scale size overflow for: " + name;
                return false;
            }
            expected_bytes = aligned + r * 4ULL;
        } else {
            close();
            error_out = "Unsupported tensor dtype for: " + name;
            return false;
        }
        if (tv.nbytes != expected_bytes) {
            close();
            error_out = "Tensor byte length mismatch for: " + name;
            return false;
        }
        tv.data = mapped_ + offset;
        tensors_.emplace(std::move(name), tv);
    }

    return true;
}

const TensorView* PackFile::find(const std::string& name) const {
    auto it = tensors_.find(name);
    return it == tensors_.end() ? nullptr : &it->second;
}

const TensorView& PackFile::require(const std::string& name) const {
    const TensorView* tv = find(name);
    if (!tv) {
        throw std::runtime_error("Missing required tensor in verdandi.pack: " + name);
    }
    return *tv;
}

}  // namespace verdandi
