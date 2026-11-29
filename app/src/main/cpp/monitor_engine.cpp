// Software input monitoring, the Android counterpart of the macOS MonitorEngine:
// capture from the input device and play it straight out of the output device, mono input
// duplicated to every output channel, with a gain and a soft limiter.
#include <jni.h>
#include <oboe/Oboe.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace {

constexpr int32_t kSampleRate = 48000;
constexpr int32_t kFifoFrames = 16384;
constexpr int32_t kScratchFrames = 4096;

class MonitorEngine : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback {
public:
    // Returns 0 on success, otherwise an oboe::Result code.
    int start(int32_t inputDevice, int32_t outputDevice) {
        std::lock_guard<std::mutex> lock(mutex_);
        stopLocked();
        failed_.store(false);

        oboe::AudioStreamBuilder in;
        in.setDirection(oboe::Direction::Input)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Exclusive)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(oboe::ChannelCount::Mono)
            ->setSampleRate(kSampleRate)
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
            ->setInputPreset(oboe::InputPreset::Unprocessed)
            ->setErrorCallback(std::shared_ptr<oboe::AudioStreamErrorCallback>(shared_from_raw()));
        if (inputDevice > 0) in.setDeviceId(inputDevice);
        oboe::Result result = in.openStream(input_);
        if (result != oboe::Result::OK) return static_cast<int>(result);

        oboe::AudioStreamBuilder out;
        out.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Exclusive)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(oboe::ChannelCount::Stereo)
            ->setSampleRate(kSampleRate)
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
            ->setUsage(oboe::Usage::Media)
            ->setContentType(oboe::ContentType::Music)
            ->setDataCallback(std::shared_ptr<oboe::AudioStreamDataCallback>(shared_from_raw()))
            ->setErrorCallback(std::shared_ptr<oboe::AudioStreamErrorCallback>(shared_from_raw()));
        if (outputDevice > 0) out.setDeviceId(outputDevice);
        result = out.openStream(output_);
        if (result != oboe::Result::OK) {
            input_->close();
            input_.reset();
            return static_cast<int>(result);
        }

        // Two bursts keep the latency low without underruns on most devices.
        output_->setBufferSizeInFrames(output_->getFramesPerBurst() * 2);
        inputChannels_ = input_->getChannelCount();
        fifoCount_ = 0;
        fifoHead_ = 0;
        fifo_.assign(static_cast<size_t>(kFifoFrames) * inputChannels_, 0.0f);
        scratch_.assign(static_cast<size_t>(kScratchFrames) * inputChannels_, 0.0f);
        running_.store(true);

        result = input_->requestStart();
        if (result == oboe::Result::OK) result = output_->requestStart();
        if (result != oboe::Result::OK) {
            stopLocked();
            return static_cast<int>(result);
        }
        return 0;
    }

    void stop() {
        std::lock_guard<std::mutex> lock(mutex_);
        stopLocked();
    }

    void setInputGain(float gain) { gain_.store(gain, std::memory_order_relaxed); }
    bool isRunning() const { return running_.load(); }
    bool hasFailed() const { return failed_.load(); }

    std::string info() {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!output_) return "";
        return std::to_string(output_->getSampleRate() / 1000) + " kHz, "
               + std::to_string(output_->getBufferSizeInFrames()) + " frames buffer";
    }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream, void* audioData,
                                          int32_t numFrames) override {
        auto* out = static_cast<float*>(audioData);
        const int32_t channels = stream->getChannelCount();
        std::fill(out, out + static_cast<size_t>(numFrames) * channels, 0.0f);
        if (!input_ || numFrames > kScratchFrames) return oboe::DataCallbackResult::Continue;

        // Pull everything the input has captured so far into the FIFO.
        while (true) {
            auto read = input_->read(scratch_.data(), kScratchFrames, 0);
            if (!read || read.value() <= 0) break;
            push(scratch_.data(), read.value());
        }
        // The two devices have different clocks; if the backlog grows, drop the oldest samples.
        const int32_t maxBacklog = numFrames * 3;
        if (fifoCount_ > maxBacklog) discard(fifoCount_ - numFrames);

        const int32_t frames = std::min(numFrames, fifoCount_);
        const float gain = gain_.load(std::memory_order_relaxed);
        for (int32_t i = 0; i < frames; ++i) {
            const float sample = softLimit(fifo_[index(i)] * gain);
            for (int32_t c = 0; c < channels; ++c) out[i * channels + c] = sample;
        }
        discard(frames);
        return oboe::DataCallbackResult::Continue;
    }

    void onErrorAfterClose(oboe::AudioStream*, oboe::Result) override {
        if (running_.load()) failed_.store(true);
    }

    // The engine lives for the whole process, so the callbacks never outlive it.
    std::shared_ptr<MonitorEngine> shared_from_raw() {
        return std::shared_ptr<MonitorEngine>(std::shared_ptr<MonitorEngine>{}, this);
    }

private:
    // Boosted peaks bend towards full scale instead of clipping hard.
    static float softLimit(float x) {
        const float magnitude = std::fabs(x);
        if (magnitude <= 0.8f) return x;
        return std::copysign(0.8f + 0.2f * std::tanh((magnitude - 0.8f) / 0.2f), x);
    }

    size_t index(int32_t frame) const {
        return static_cast<size_t>((fifoHead_ + frame) % kFifoFrames) * inputChannels_;
    }

    void push(const float* samples, int32_t frames) {
        for (int32_t i = 0; i < frames; ++i) {
            if (fifoCount_ >= kFifoFrames) discard(1);
            const size_t at = index(fifoCount_);
            for (int32_t c = 0; c < inputChannels_; ++c) fifo_[at + c] = samples[i * inputChannels_ + c];
            ++fifoCount_;
        }
    }

    void discard(int32_t frames) {
        frames = std::min(frames, fifoCount_);
        fifoHead_ = (fifoHead_ + frames) % kFifoFrames;
        fifoCount_ -= frames;
    }

    void stopLocked() {
        running_.store(false);
        if (output_) {
            output_->stop();
            output_->close();
            output_.reset();
        }
        if (input_) {
            input_->stop();
            input_->close();
            input_.reset();
        }
    }

    std::mutex mutex_;
    std::shared_ptr<oboe::AudioStream> input_;
    std::shared_ptr<oboe::AudioStream> output_;
    std::atomic<float> gain_{1.0f};
    std::atomic<bool> running_{false};
    std::atomic<bool> failed_{false};

    // Only touched from the output callback.
    std::vector<float> fifo_;
    std::vector<float> scratch_;
    int32_t inputChannels_ = 1;
    int32_t fifoHead_ = 0;
    int32_t fifoCount_ = 0;
};

MonitorEngine& engine() {
    static MonitorEngine instance;
    return instance;
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL Java_com_jamthrough_NativeEngine_nativeStart(JNIEnv*, jobject, jint input, jint output) {
    return engine().start(input, output);
}

JNIEXPORT void JNICALL Java_com_jamthrough_NativeEngine_nativeStop(JNIEnv*, jobject) { engine().stop(); }

JNIEXPORT void JNICALL Java_com_jamthrough_NativeEngine_nativeSetInputGain(JNIEnv*, jobject, jfloat gain) {
    engine().setInputGain(gain);
}

JNIEXPORT jboolean JNICALL Java_com_jamthrough_NativeEngine_nativeIsRunning(JNIEnv*, jobject) {
    return engine().isRunning();
}

JNIEXPORT jboolean JNICALL Java_com_jamthrough_NativeEngine_nativeHasFailed(JNIEnv*, jobject) {
    return engine().hasFailed();
}

JNIEXPORT jstring JNICALL Java_com_jamthrough_NativeEngine_nativeInfo(JNIEnv* env, jobject) {
    return env->NewStringUTF(engine().info().c_str());
}

}  // extern "C"
