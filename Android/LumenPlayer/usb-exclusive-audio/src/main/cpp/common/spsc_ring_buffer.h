#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

namespace usb_exclusive {

/**
 * 无锁单生产者单消费者字节环形缓冲（SPSC Ring Buffer）。
 * 适用于 USB Isochronous 实时线程与 Kotlin/JNI 写入线程之间零锁零抖动传输。
 * 容量自动向上取整为 2 的幂次以使用位掩码取模。
 */
class SpscRingBuffer {
public:
    explicit SpscRingBuffer(size_t requestedCapacity = 512 * 1024) {
        size_t cap = 1024;
        while (cap < requestedCapacity) cap <<= 1;
        buffer_.resize(cap);
        mask_ = cap - 1;
    }

    size_t capacity() const { return buffer_.size(); }

    size_t availableRead() const {
        const size_t w = writePos_.load(std::memory_order_acquire);
        const size_t r = readPos_.load(std::memory_order_relaxed);
        return (w - r);
    }

    size_t availableWrite() const {
        const size_t w = writePos_.load(std::memory_order_relaxed);
        const size_t r = readPos_.load(std::memory_order_acquire);
        return buffer_.size() - (w - r);
    }

    void clear() {
        readPos_.store(0, std::memory_order_relaxed);
        writePos_.store(0, std::memory_order_release);
    }

    /** 仅在生产者/消费者均已停止时调用（如 open/切歌阶段）。 */
    void resize(size_t requestedCapacity) {
        size_t cap = 1024;
        while (cap < requestedCapacity) cap <<= 1;
        buffer_.assign(cap, 0);
        mask_ = cap - 1;
        clear();
    }

    size_t write(const uint8_t* data, size_t len) {
        if (!data || len == 0) return 0;
        const size_t w = writePos_.load(std::memory_order_relaxed);
        const size_t r = readPos_.load(std::memory_order_acquire);
        const size_t freeSpace = buffer_.size() - (w - r);
        const size_t toWrite = len < freeSpace ? len : freeSpace;
        if (toWrite == 0) return 0;

        const size_t idx = w & mask_;
        const size_t first = buffer_.size() - idx;
        if (toWrite <= first) {
            std::memcpy(buffer_.data() + idx, data, toWrite);
        } else {
            std::memcpy(buffer_.data() + idx, data, first);
            std::memcpy(buffer_.data(), data + first, toWrite - first);
        }
        writePos_.store(w + toWrite, std::memory_order_release);
        return toWrite;
    }

    size_t read(uint8_t* dst, size_t len) {
        if (!dst || len == 0) return 0;
        const size_t w = writePos_.load(std::memory_order_acquire);
        const size_t r = readPos_.load(std::memory_order_relaxed);
        const size_t avail = w - r;
        const size_t toRead = len < avail ? len : avail;
        if (toRead == 0) return 0;

        const size_t idx = r & mask_;
        const size_t first = buffer_.size() - idx;
        if (toRead <= first) {
            std::memcpy(dst, buffer_.data() + idx, toRead);
        } else {
            std::memcpy(dst, buffer_.data() + idx, first);
            std::memcpy(dst + first, buffer_.data(), toRead - first);
        }
        readPos_.store(r + toRead, std::memory_order_release);
        return toRead;
    }

private:
    std::vector<uint8_t> buffer_;
    size_t mask_ = 0;
    alignas(64) std::atomic<size_t> writePos_{0};
    alignas(64) std::atomic<size_t> readPos_{0};
};

} // namespace usb_exclusive
