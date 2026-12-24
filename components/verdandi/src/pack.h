#ifndef VERDANDI_PACK_H_
#define VERDANDI_PACK_H_

#include <cstdint>
#include <string>
#include <unordered_map>
#include <vector>

namespace verdandi {

constexpr uint32_t kPackVersion = 1;
constexpr uint32_t kDtypeFp32 = 1;
constexpr uint32_t kDtypeQ8Row = 2;

struct TensorView {
    uint32_t dtype = 0;
    uint32_t ndim = 0;
    uint32_t dims[4] = {0, 0, 0, 0};
    const uint8_t* data = nullptr;
    uint64_t nbytes = 0;

    bool is_q8() const { return dtype == kDtypeQ8Row; }
    bool is_fp32() const { return dtype == kDtypeFp32; }

    const float* fp32() const {
        return reinterpret_cast<const float*>(data);
    }

    const int8_t* q8_weights() const {
        return reinterpret_cast<const int8_t*>(data);
    }

    const float* q8_scales() const {
        uint64_t q_bytes = static_cast<uint64_t>(dims[0]) * static_cast<uint64_t>(dims[1]);
        uint64_t aligned = (q_bytes + 63ULL) & ~63ULL;
        return reinterpret_cast<const float*>(data + aligned);
    }
};

class PackFile {
public:
    PackFile() = default;
    ~PackFile();

    PackFile(const PackFile&) = delete;
    PackFile& operator=(const PackFile&) = delete;

    bool open(const std::string& path, std::string& error_out);
    void close();

    const TensorView* find(const std::string& name) const;
    const TensorView& require(const std::string& name) const;

    bool is_quantized() const { return quantized_; }
    const std::vector<std::string>& vocab() const { return vocab_; }
    const std::string& metadata_json() const { return metadata_json_; }

private:
    const uint8_t* mapped_ = nullptr;
    uint64_t mapped_size_ = 0;
#if defined(_WIN32)
    void* os_handle1_ = nullptr;
    void* os_handle2_ = nullptr;
#else
    int os_fd_ = -1;
#endif

    bool quantized_ = false;
    std::string metadata_json_;
    std::vector<std::string> vocab_;
    std::unordered_map<std::string, TensorView> tensors_;
};

}  // namespace verdandi

#endif  // VERDANDI_PACK_H_
