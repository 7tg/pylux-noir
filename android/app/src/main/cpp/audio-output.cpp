// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#include "audio-output.h"

#include "circular-buf.hpp"

#include <chiaki/log.h>
#include <chiaki/thread.h>

#include <oboe/Oboe.h>

#include <memory>
#include <mutex>

#define BUFFER_CHUNK_SIZE 1024
#define BUFFER_CHUNKS_COUNT 32

// If this many chunks (5.3 ms each at 48 kHz stereo) stayed unused for a whole second, they are only
// delay, left over from a network hiccup. Drop them down to the number to keep.
#define SPARE_CHUNKS_MAX 4
#define SPARE_CHUNKS_KEEP 2

using AudioBuffer = CircularBuffer<BUFFER_CHUNKS_COUNT, BUFFER_CHUNK_SIZE>;

struct AudioOutput: public std::enable_shared_from_this<AudioOutput>, public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback
{
	ChiakiLog *log;
	AudioBuffer buf;

	std::mutex mutex; // guards closed, stream, channels and rate
	bool closed = false; // log must not be used anymore
	std::shared_ptr<oboe::AudioStream> stream;
	uint32_t channels = 0;
	uint32_t rate = 0;

	// Only used in onAudioReady()
	size_t spare_chunks = BUFFER_CHUNKS_COUNT; // fewest chunks left over since the last check
	int32_t spare_frames = 0; // frames played since the last check

	oboe::DataCallbackResult onAudioReady(oboe::AudioStream *stream, void *audio_data, int32_t num_frames) override;
	void onErrorAfterClose(oboe::AudioStream *stream, oboe::Result error) override;
};

// The handle given to C. Oboe's streams share ownership, because their error thread can outlive it.
using AudioOutputHandle = std::shared_ptr<AudioOutput>;

/** Call with ao->mutex held. */
static void open_stream(const AudioOutputHandle &ao)
{
	oboe::AudioStreamBuilder builder;
	builder.setPerformanceMode(oboe::PerformanceMode::LowLatency)
		->setSharingMode(oboe::SharingMode::Exclusive)
		->setFormat(oboe::AudioFormat::I16)
		->setChannelCount(ao->channels)
		->setSampleRate(ao->rate)
		->setDataCallback(std::static_pointer_cast<oboe::AudioStreamDataCallback>(ao))
		->setErrorCallback(std::static_pointer_cast<oboe::AudioStreamErrorCallback>(ao));

	auto result = builder.openStream(ao->stream);
	if(result != oboe::Result::OK)
	{
		CHIAKI_LOGE(ao->log, "Audio Output failed to open Oboe stream: %s", oboe::convertToText(result));
		ao->stream = nullptr;
		return;
	}
	CHIAKI_LOGI(ao->log, "Audio Output opened Oboe stream");

	result = ao->stream->start();
	if(result == oboe::Result::OK)
		CHIAKI_LOGI(ao->log, "Audio Output started Oboe stream");
	else
		CHIAKI_LOGE(ao->log, "Audio Output failed to start Oboe stream: %s", oboe::convertToText(result));
}

/** Call without the mutex held: closing waits for callbacks. */
static void close_stream(const std::shared_ptr<oboe::AudioStream> &stream)
{
	if(!stream)
		return;
	stream->stop();
	stream->close();
}

extern "C" void *android_chiaki_audio_output_new(ChiakiLog *log)
{
	auto ao = std::make_shared<AudioOutput>();
	ao->log = log;
	return new AudioOutputHandle(ao);
}

extern "C" void android_chiaki_audio_output_free(void *audio_output)
{
	if(!audio_output)
		return;
	auto handle = reinterpret_cast<AudioOutputHandle *>(audio_output);
	std::shared_ptr<oboe::AudioStream> stream;
	{
		std::lock_guard<std::mutex> lock((*handle)->mutex);
		(*handle)->closed = true;
		stream.swap((*handle)->stream);
	}
	close_stream(stream);
	delete handle;
}

extern "C" void android_chiaki_audio_output_settings(uint32_t channels, uint32_t rate, void *audio_output)
{
	auto &ao = *reinterpret_cast<AudioOutputHandle *>(audio_output);

	std::shared_ptr<oboe::AudioStream> old_stream;
	{
		std::lock_guard<std::mutex> lock(ao->mutex);
		old_stream.swap(ao->stream);
	}
	close_stream(old_stream);

	std::lock_guard<std::mutex> lock(ao->mutex);
	ao->channels = channels;
	ao->rate = rate;
	open_stream(ao);
}

extern "C" void android_chiaki_audio_output_frame(int16_t *buf, size_t samples_count, void *audio_output)
{
	auto &ao = *reinterpret_cast<AudioOutputHandle *>(audio_output);

	size_t buf_size = samples_count * sizeof(int16_t);
	size_t pushed = ao->buf.Push(reinterpret_cast<uint8_t *>(buf), buf_size);
	if(pushed < buf_size)
		CHIAKI_LOGW(ao->log, "Audio Output Buffer Overflow!");
}

oboe::DataCallbackResult AudioOutput::onAudioReady(oboe::AudioStream *stream, void *audio_data, int32_t num_frames)
{
	if(stream->getFormat() != oboe::AudioFormat::I16)
	{
		CHIAKI_LOGE(log, "Oboe stream has invalid format in callback");
		return oboe::DataCallbackResult::Stop;
	}

	int32_t bytes_per_frame = stream->getBytesPerFrame();
	size_t buf_size_requested = static_cast<size_t>(bytes_per_frame * num_frames);
	auto out = reinterpret_cast<uint8_t *>(audio_data);

	size_t buf_size_delivered = buf.Pop(out, buf_size_requested);

	if(buf_size_delivered < buf_size_requested)
	{
		CHIAKI_LOGV(log, "Audio Output Buffer Underflow!");
		memset(out + buf_size_delivered, 0, buf_size_requested - buf_size_delivered);
	}

	size_t chunks = buf.ChunksAvailable();
	if(chunks < spare_chunks)
		spare_chunks = chunks;
	spare_frames += num_frames;
	if(spare_frames >= stream->getSampleRate())
	{
		if(spare_chunks >= SPARE_CHUNKS_MAX)
		{
			buf.DropChunks(spare_chunks - SPARE_CHUNKS_KEEP);
			CHIAKI_LOGI(log, "Audio Output dropped %u late chunks", (unsigned)(spare_chunks - SPARE_CHUNKS_KEEP));
		}
		spare_chunks = BUFFER_CHUNKS_COUNT;
		spare_frames = 0;
	}

	return oboe::DataCallbackResult::Continue;
}

/** Called on a thread of its own, e.g. when headphones are plugged in: play on the new device. */
void AudioOutput::onErrorAfterClose(oboe::AudioStream *failed_stream, oboe::Result error)
{
	std::lock_guard<std::mutex> lock(mutex);
	if(closed || stream.get() != failed_stream)
		return;
	CHIAKI_LOGW(log, "Oboe stream closed: %s, reopening", oboe::convertToText(error));
	open_stream(shared_from_this());
}
