// SPDX-License-Identifier: GPL-3.0-or-later
// HIAI ModelManager ABI adapter for the Huawei CV10 HandSDK.
#include "hiai_compat/include/HiAiModelManagerService.h"

#include "DlContainer/IDlContainer.hpp"
#include "DlSystem/ITensorFactory.hpp"
#include "DlSystem/RuntimeList.hpp"
#include "DlSystem/StringList.hpp"
#include "DlSystem/TensorMap.hpp"
#include "DlSystem/TensorShape.hpp"
#include "SNPE/SNPE.hpp"
#include "SNPE/SNPEBuilder.hpp"
#include "SNPE/SNPEFactory.hpp"

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <fstream>
#include <iterator>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>
#include <android/log.h>

namespace hiai {

// libVR6Dof.so allocates these classes in place inside its own shared_ptr
// control blocks (mov w0, #0x50/#0xa0/#0xb8/#0x30 then operator new). Writing
// past those budgets corrupts Scudo chunk headers. Keep our layouts within them.
static_assert(sizeof(AiTensor) <= 0x38, "AiTensor exceeds libVR6Dof allocation budget");
static_assert(sizeof(AiModelMngerClient) <= 0x88, "AiModelMngerClient exceeds libVR6Dof allocation budget");
static_assert(sizeof(AiModelDescription) <= 0xa0, "AiModelDescription exceeds libVR6Dof allocation budget");
static_assert(sizeof(AiModelBuilder) <= 0x18, "AiModelBuilder exceeds libVR6Dof allocation budget");

// Fixed-point 640x480 -> 480x352 bilinear resize + /255 normalization written
// directly into SNPE's ITensor buffer (eliminating both float scalar division
// overhead and a 1.35 MB intermediate copy on every 30 Hz HandSDK frame).
struct FixedLut {
	int idx0;
	int idx1;
	uint16_t w0;
	uint16_t w1;
};

struct ResizeLut {
	static constexpr int src_w = 640, src_h = 480, dst_w = 480, dst_h = 352;
	static constexpr int x_shift = 8;
	static constexpr int y_shift = 8;
	std::array<FixedLut, dst_w> x_lut{};
	std::array<FixedLut, dst_h> y_lut{};

	ResizeLut()
	{
		for (int x = 0; x < dst_w; ++x) {
			const float fx = (static_cast<float>(x) + 0.5f) * src_w / dst_w - 0.5f;
			const float fl = std::floor(fx);
			const int x0 = std::clamp(static_cast<int>(fl), 0, src_w - 1);
			const int x1 = std::min(x0 + 1, src_w - 1);
			const float wx = std::clamp(fx - fl, 0.0f, 1.0f);
			const uint16_t iw1 = static_cast<uint16_t>(std::lround(wx * (1 << x_shift)));
			const uint16_t iw0 = static_cast<uint16_t>((1 << x_shift) - iw1);
			x_lut[static_cast<size_t>(x)] = {x0, x1, iw0, iw1};
		}
		for (int y = 0; y < dst_h; ++y) {
			const float fy = (static_cast<float>(y) + 0.5f) * src_h / dst_h - 0.5f;
			const float fl = std::floor(fy);
			const int y0 = std::clamp(static_cast<int>(fl), 0, src_h - 1);
			const int y1 = std::min(y0 + 1, src_h - 1);
			const float wy = std::clamp(fy - fl, 0.0f, 1.0f);
			const uint16_t iw1 = static_cast<uint16_t>(std::lround(wy * (1 << y_shift)));
			const uint16_t iw0 = static_cast<uint16_t>((1 << y_shift) - iw1);
			y_lut[static_cast<size_t>(y)] = {y0, y1, iw0, iw1};
		}
	}
};

class AiModelMngerClientImpl {
public:
	std::unique_ptr<zdl::DlContainer::IDlContainer> container;
	std::unique_ptr<zdl::SNPE::SNPE> snpe;
	std::unique_ptr<zdl::DlSystem::ITensor> input_tensor;
	std::vector<float> model_input;
	std::vector<float> output_scratch;
	std::mutex mutex;
	uint32_t inference_count = 0;
	double resize_ms_sum = 0.0;
	double exec_ms_sum = 0.0;
	double post_ms_sum = 0.0;
	double max_total_ms = 0.0;
#ifndef NDEBUG
	std::string diagnostic_dir;
#endif
};

class AiModelBuilderImpl {};

class MembufferUtil {
public:
	static MemBuffer *create(const void *data, uint32_t size)
	{
		if (!data || size == 0) return nullptr;
		auto *buffer = new (std::nothrow) MemBuffer;
		if (!buffer) return nullptr;
		buffer->data_ = new (std::nothrow) uint8_t[size];
		if (!buffer->data_) {
			delete buffer;
			return nullptr;
		}
		std::memcpy(buffer->data_, data, size);
		buffer->SetMemBufferData(buffer->data_);
		buffer->SetMemBufferSize(size);
		buffer->SetAppAllocFlag(true);
		return buffer;
	}

	static void destroy(MemBuffer *buffer)
	{
		if (!buffer) return;
		delete[] static_cast<uint8_t *>(buffer->data_);
		buffer->data_ = nullptr;
		buffer->SetMemBufferData(nullptr);
		buffer->SetMemBufferSize(0);
		delete buffer;
	}
};

static std::mutex model_path_mutex;
static std::string model_path;
static std::string native_library_dir;

static uint16_t
float_to_half(float value)
{
	uint32_t bits;
	std::memcpy(&bits, &value, sizeof(bits));
	const uint32_t sign = (bits >> 16) & 0x8000;
	int32_t exponent = static_cast<int32_t>((bits >> 23) & 0xff) - 127 + 15;
	uint32_t mantissa = bits & 0x7fffff;
	if (exponent <= 0) {
		if (exponent < -10) return static_cast<uint16_t>(sign);
		mantissa = (mantissa | 0x800000) >> (1 - exponent);
		return static_cast<uint16_t>(sign | ((mantissa + 0x1000) >> 13));
	}
	if (exponent >= 31) return static_cast<uint16_t>(sign | 0x7c00 | (mantissa ? 0x0200 : 0));
	// Rounding can produce mantissa 0x400. Add it so the carry advances the
	// exponent (OR would turn values just below 0.5 into 0.25 for odd exponents).
	return static_cast<uint16_t>(sign | ((static_cast<uint32_t>(exponent) << 10) + ((mantissa + 0x1000) >> 13)));
}

static void
resize_y8_to_model_input(const uint8_t *source, float *destination, size_t batch)
{
	static const ResizeLut lut;
	constexpr int src_w = ResizeLut::src_w, src_h = ResizeLut::src_h;
	constexpr int dst_w = ResizeLut::dst_w, dst_h = ResizeLut::dst_h;
	constexpr float inv_scale = 1.0f / (255.0f * static_cast<float>(1 << (ResizeLut::x_shift + ResizeLut::y_shift)));
	for (size_t n = 0; n < batch; ++n) {
		const uint8_t *plane = source + n * src_w * src_h;
		float *out = destination + n * dst_w * dst_h;
		for (int y = 0; y < dst_h; ++y) {
			const auto &yl = lut.y_lut[static_cast<size_t>(y)];
			const uint8_t *row0 = plane + yl.idx0 * src_w;
			const uint8_t *row1 = plane + yl.idx1 * src_w;
			float *dst_row = out + y * dst_w;
			const uint32_t wy0 = yl.w0;
			const uint32_t wy1 = yl.w1;
			// 480 / 640 = 3 / 4: every 3 destination pixels sample 4 source pixels.
			for (int x = 0; x < dst_w; ++x) {
				const auto &xl = lut.x_lut[static_cast<size_t>(x)];
				const uint32_t top = static_cast<uint32_t>(row0[xl.idx0]) * xl.w0 +
				                     static_cast<uint32_t>(row0[xl.idx1]) * xl.w1;
				const uint32_t bot = static_cast<uint32_t>(row1[xl.idx0]) * xl.w0 +
				                     static_cast<uint32_t>(row1[xl.idx1]) * xl.w1;
				dst_row[x] = static_cast<float>(top * wy0 + bot * wy1) * inv_scale;
			}
		}
	}
}

static bool
write_head(const zdl::DlSystem::ITensor *source, AiTensor *destination, uint32_t channels, uint32_t height,
           uint32_t width, std::vector<float> &values)
{
	if (!source || !destination || !destination->GetBuffer()) return false;
	const size_t elements = static_cast<size_t>(2) * channels * height * width;
	if (source->getSize() != elements) return false;
	const size_t destination_element_size = destination->GetSize() / elements;
	if (destination->GetSize() % elements != 0 || (destination_element_size != 2 && destination_element_size != 4)) return false;
	const float *src_base = &(*source->cbegin());
	if (!src_base) return false;
	const size_t hw = static_cast<size_t>(height) * width;
	const size_t chw = static_cast<size_t>(channels) * hw;
	if (destination_element_size == 4) {
		auto *dst = static_cast<float *>(destination->GetBuffer());
		for (uint32_t n = 0; n < 2; ++n) {
			const float *src_n = src_base + static_cast<size_t>(n) * chw;
			float *dst_n = dst + static_cast<size_t>(n) * chw;
			for (size_t pos = 0; pos < hw; ++pos) {
				const float *src_p = src_n + pos * channels;
				for (uint32_t c = 0; c < channels; ++c) {
					dst_n[static_cast<size_t>(c) * hw + pos] = src_p[c];
				}
			}
		}
		return true;
	}
	auto *dst = static_cast<uint16_t *>(destination->GetBuffer());
	for (uint32_t n = 0; n < 2; ++n) {
		const float *src_n = src_base + static_cast<size_t>(n) * chw;
		uint16_t *dst_n = dst + static_cast<size_t>(n) * chw;
		for (size_t pos = 0; pos < hw; ++pos) {
			const float *src_p = src_n + pos * channels;
			for (uint32_t c = 0; c < channels; ++c) {
				dst_n[static_cast<size_t>(c) * hw + pos] = float_to_half(src_p[c]);
			}
		}
	}
	return true;
}

static size_t
element_size(HIAI_DataType type)
{
	switch (type) {
	case HIAI_DATATYPE_FLOAT16:
	case HIAI_DATATYPE_INT16: return 2;
	case HIAI_DATATYPE_FLOAT32:
	case HIAI_DATATYPE_INT32:
	case HIAI_DATATYPE_UINT32: return 4;
	case HIAI_DATATYPE_INT64:
	case HIAI_DATATYPE_DOUBLE: return 8;
	default: return 1;
	}
}

std::string
AiContext::GetPara(const std::string &key) const
{
	auto it = paras_.find(key);
	return it == paras_.end() ? std::string{} : it->second;
}

void AiContext::AddPara(const std::string &key, const std::string &value) { paras_[key] = value; }
void AiContext::SetPara(const std::string &key, const std::string &value) { paras_[key] = value; }
void AiContext::DelPara(const std::string &key) { paras_.erase(key); }
void AiContext::ClearPara() { paras_.clear(); }

AIStatus
AiContext::GetAllKeys(std::vector<std::string> &keys)
{
	keys.clear();
	for (const auto &entry : paras_) keys.push_back(entry.first);
	return AI_SUCCESS;
}

TensorDimension::TensorDimension() = default;
TensorDimension::~TensorDimension() = default;
TensorDimension::TensorDimension(uint32_t number, uint32_t channel, uint32_t height, uint32_t width)
    : n(number), c(channel), h(height), w(width)
{}
void TensorDimension::SetNumber(uint32_t value) { n = value; }
uint32_t TensorDimension::GetNumber() const { return n; }
void TensorDimension::SetChannel(uint32_t value) { c = value; }
uint32_t TensorDimension::GetChannel() const { return c; }
void TensorDimension::SetHeight(uint32_t value) { h = value; }
uint32_t TensorDimension::GetHeight() const { return h; }
void TensorDimension::SetWidth(uint32_t value) { w = value; }
uint32_t TensorDimension::GetWidth() const { return w; }
bool TensorDimension::IsEqual(const TensorDimension &other)
{
	return n == other.n && c == other.c && h == other.h && w == other.w;
}

AiTensor::AiTensor() = default;
AiTensor::~AiTensor()
{
	std::free(buffer_);
	buffer_ = nullptr;
	size_ = 0;
}

AIStatus
AiTensor::Init(const TensorDimension *dim)
{
	return Init(dim, HIAI_DATATYPE_UINT8);
}

AIStatus
AiTensor::Init(const TensorDimension *dim, HIAI_DataType type)
{
	if (!dim) return AI_INVALID_PARA;
	const uint64_t count = static_cast<uint64_t>(dim->GetNumber()) * dim->GetChannel() * dim->GetHeight() * dim->GetWidth();
	const uint64_t bytes = count * element_size(type);
	if (bytes == 0 || bytes > UINT32_MAX) return AI_INVALID_PARA;
	void *next = std::calloc(1, static_cast<size_t>(bytes));
	if (!next) return AI_FAILED;
	std::free(buffer_);
	buffer_ = next;
	size_ = static_cast<uint32_t>(bytes);
	tensorDimension_ = *dim;
	return AI_SUCCESS;
}

AIStatus
AiTensor::Init(const NativeHandle &, const TensorDimension *dim, HIAI_DataType type)
{
	return Init(dim, type);
}

AIStatus
AiTensor::Init(uint32_t number, uint32_t height, uint32_t width, AiTensorImage_Format format)
{
	uint32_t channels = (format == AiTensorImage_RGB888_U8 || format == AiTensorImage_BGR888_U8) ? 3 : 1;
	TensorDimension dim(number, channels, height, width);
	return Init(&dim, HIAI_DATATYPE_UINT8);
}

AIStatus
AiTensor::InitWithSize(uint32_t n, uint32_t c, uint32_t h, uint32_t w, uint32_t bytes)
{
	if (!bytes) return AI_INVALID_PARA;
	void *next = std::calloc(1, bytes);
	if (!next) return AI_FAILED;
	std::free(buffer_);
	buffer_ = next;
	size_ = bytes;
	tensorDimension_ = TensorDimension(n, c, h, w);
	return AI_SUCCESS;
}

void *AiTensor::GetBuffer() const { return buffer_; }
uint32_t AiTensor::GetSize() const { return size_; }
AIStatus AiTensor::SetTensorDimension(const TensorDimension *dim)
{
	if (!dim) return AI_INVALID_PARA;
	tensorDimension_ = *dim;
	return AI_SUCCESS;
}
TensorDimension AiTensor::GetTensorDimension() const { return tensorDimension_; }
void *AiTensor::GetTensorBuffer() const { return buffer_; }

AiModelDescription::AiModelDescription(const std::string &name, int32_t frequency, int32_t framework,
                                     int32_t modelType, int32_t deviceType)
    : model_name_(name), frequency_(frequency), framework_(framework), modelType_(modelType), deviceType_(deviceType)
{}

AiModelDescription::~AiModelDescription()
{
	std::free(modelNetBuffer_);
	modelNetBuffer_ = nullptr;
	modelNetSize_ = 0;
}

const std::string &AiModelDescription::GetName() const
{
	return model_name_;
}
void *AiModelDescription::GetModelBuffer() const { return modelNetBuffer_; }
int32_t AiModelDescription::GetFrequency() const { return frequency_; }
int32_t AiModelDescription::GetFramework() const { return framework_; }
int32_t AiModelDescription::GetModelType() const { return modelType_; }
int32_t AiModelDescription::GetDeviceType() const { return deviceType_; }
uint32_t AiModelDescription::GetModelNetSize() const { return modelNetSize_; }

AIStatus
AiModelDescription::SetModelBuffer(const void *data, uint32_t size)
{
	if (!data || !size) return AI_INVALID_PARA;
	void *copy = std::malloc(size);
	if (!copy) return AI_FAILED;
	std::memcpy(copy, data, size);
	std::free(modelNetBuffer_);
	modelNetBuffer_ = copy;
	modelNetSize_ = size;
	return AI_SUCCESS;
}

void *MemBuffer::GetMemBufferData() { return data_; }
uint32_t MemBuffer::GetMemBufferSize() { return size_; }
void MemBuffer::SetMemBufferSize(uint32_t size) { size_ = size; }
void MemBuffer::SetMemBufferData(void *data) { data_ = data; }
void MemBuffer::SetServerMem(void *memory) { servermem_ = memory; }
void MemBuffer::SetAppAllocFlag(bool owned) { isAppAlloc_ = owned; }
void *MemBuffer::GetServerMem() { return servermem_; }
bool MemBuffer::GetAppAllocFlag() { return isAppAlloc_; }

AiModelBuilder::AiModelBuilder(std::shared_ptr<AiModelMngerClient>)
    : builderImpl_(std::make_shared<AiModelBuilderImpl>())
{}
AiModelBuilder::~AiModelBuilder() = default;
AIStatus AiModelBuilder::BuildModel(const std::vector<MemBuffer *> &, MemBuffer *, uint32_t &) { return AI_INVALID_API; }
MemBuffer *AiModelBuilder::ReadBinaryProto(const std::string path) { return InputMemBufferCreate(path); }
MemBuffer *AiModelBuilder::ReadBinaryProto(void *data, uint32_t size) { return InputMemBufferCreate(data, size); }
MemBuffer *AiModelBuilder::InputMemBufferCreate(void *data, uint32_t size) { return MembufferUtil::create(data, size); }
MemBuffer *AiModelBuilder::InputMemBufferCreate(const std::string path)
{
	std::ifstream input(path, std::ios::binary);
	if (!input) return nullptr;
	std::vector<uint8_t> bytes((std::istreambuf_iterator<char>(input)), std::istreambuf_iterator<char>());
	return bytes.empty() || bytes.size() > UINT32_MAX ? nullptr : MembufferUtil::create(bytes.data(), static_cast<uint32_t>(bytes.size()));
}
MemBuffer *AiModelBuilder::OutputMemBufferCreate(int32_t, const std::vector<MemBuffer *> &) { return nullptr; }
void AiModelBuilder::MemBufferDestroy(MemBuffer *buffer) { MembufferUtil::destroy(buffer); }
AIStatus AiModelBuilder::MemBufferExportFile(MemBuffer *, uint32_t, const std::string) { return AI_INVALID_API; }

AiModelMngerClient::AiModelMngerClient() : clientImpl_(std::make_shared<AiModelMngerClientImpl>()) {}
AiModelMngerClient::~AiModelMngerClient() { UnLoadModel(); }

AIStatus AiModelMngerClient::Init(std::shared_ptr<AiModelManagerClientListener>) { return AI_SUCCESS; }

AIStatus
AiModelMngerClient::Load(std::vector<std::shared_ptr<AiModelDescription>> &models)
{
	if (!clientImpl_ || models.empty()) return AI_INVALID_PARA;
	std::string path, native_dir;
	{
		std::lock_guard<std::mutex> lock(model_path_mutex);
		path = model_path;
		native_dir = native_library_dir;
	}
	if (path.empty()) return AI_INVALID_PARA;
	// Make the device's V73 HTP skeleton visible to FastRPC before SNPE opens DSP.
	const std::string adsp_path = native_dir + ";/system/app/ArLauncher/lib/arm64;/odm/lib/rfsa/adsp;"
	                              "/vendor/lib/rfsa/adsp;/system/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp";
	setenv("ADSP_LIBRARY_PATH", adsp_path.c_str(), 1);
	if (!zdl::SNPE::SNPEFactory::isRuntimeAvailable(zdl::DlSystem::Runtime_t::DSP_FIXED8_TF)) {
		__android_log_print(ANDROID_LOG_ERROR, "Cv10SnpeHiai", "SNPE DSP/HTP runtime is unavailable");
		return AI_INVALID_API;
	}
	auto container = zdl::DlContainer::IDlContainer::open(path);
	if (!container) return AI_FAILED;
	zdl::DlSystem::StringList outputs;
	outputs.append("hand_head_0");
	outputs.append("hand_head_1");
	zdl::DlSystem::RuntimeList runtimes(zdl::DlSystem::Runtime_t::DSP_FIXED8_TF);
	zdl::SNPE::SNPEBuilder builder(container.get());
	auto snpe = builder.setRuntimeProcessorOrder(runtimes)
	                 .setOutputTensors(outputs)
	                 .setUseUserSuppliedBuffers(0)
	                 .build();
	if (!snpe) {
		__android_log_print(ANDROID_LOG_ERROR, "Cv10SnpeHiai", "SNPE could not build the HTP graph");
		return AI_FAILED;
	}
	__android_log_print(ANDROID_LOG_INFO, "Cv10SnpeHiai", "Loaded DLC on SNPE DSP/HTP: %s", path.c_str());
	std::lock_guard<std::mutex> lock(clientImpl_->mutex);
	clientImpl_->container = std::move(container);
	clientImpl_->snpe = std::move(snpe);
	zdl::DlSystem::TensorShape input_shape({2, 352, 480, 1});
	clientImpl_->input_tensor = zdl::SNPE::SNPEFactory::getTensorFactory().createTensor(input_shape);
	clientImpl_->model_input.resize(2u * 352u * 480u);
	clientImpl_->output_scratch.reserve(2u * 18u * 22u * 30u);
#ifndef NDEBUG
	clientImpl_->diagnostic_dir = path.substr(0, path.find_last_of("/\\"));
#endif
	return AI_SUCCESS;
}

AIStatus
AiModelMngerClient::GetModelIOTensorDim(const std::string &, std::vector<TensorDimension> &inputs,
                                        std::vector<TensorDimension> &outputs)
{
	inputs.clear();
	outputs.clear();
	inputs.emplace_back(2, 1, 480, 640);
	outputs.emplace_back(2, 18, 22, 30);
	outputs.emplace_back(2, 18, 11, 15);
	return AI_SUCCESS;
}

AIStatus
AiModelMngerClient::Process(AiContext &, std::vector<std::shared_ptr<AiTensor>> &inputs,
                            std::vector<std::shared_ptr<AiTensor>> &outputs, uint32_t, int32_t &stamp)
{
	stamp = 0;
	if (!clientImpl_ || inputs.size() != 1 || outputs.size() != 2 || !inputs[0] || !outputs[0] || !outputs[1])
		return AI_INVALID_PARA;
	std::lock_guard<std::mutex> lock(clientImpl_->mutex);
	if (!clientImpl_->snpe) return AI_NOT_INIT;
	constexpr size_t source_pixels = 2u * 640u * 480u;
	if (inputs[0]->GetSize() != source_pixels || !inputs[0]->GetBuffer()) return AI_INVALID_PARA;
#ifndef NDEBUG
	if (clientImpl_->inference_count < 3 && !clientImpl_->diagnostic_dir.empty()) {
		std::string diagnostic_path = clientImpl_->diagnostic_dir + "/hiai-input-"
		                              + std::to_string(clientImpl_->inference_count) + ".y8";
		std::ofstream capture(diagnostic_path, std::ios::binary);
		capture.write(static_cast<const char *>(inputs[0]->GetBuffer()), source_pixels);
		if (capture) __android_log_print(ANDROID_LOG_INFO, "Cv10SnpeHiai", "Saved diagnostic input: %s",
		                                diagnostic_path.c_str());
	}
#endif
	if (clientImpl_->inference_count == 0) {
		__android_log_print(ANDROID_LOG_INFO, "Cv10SnpeHiai", "HTP tensor bytes input=%u output0=%u output1=%u",
		                    inputs[0]->GetSize(), outputs[0]->GetSize(), outputs[1]->GetSize());
	}
	if (!clientImpl_->input_tensor || clientImpl_->input_tensor->getSize() != 2u * 352u * 480u) {
		zdl::DlSystem::TensorShape shape({2, 352, 480, 1});
		clientImpl_->input_tensor = zdl::SNPE::SNPEFactory::getTensorFactory().createTensor(shape);
		if (!clientImpl_->input_tensor || clientImpl_->input_tensor->getSize() != 2u * 352u * 480u) return AI_FAILED;
	}
	if (clientImpl_->model_input.size() != 2u * 352u * 480u) {
		clientImpl_->model_input.resize(2u * 352u * 480u);
	}
	using Clock = std::chrono::steady_clock;
	const auto t0 = Clock::now();
	// ITensor::begin() is a trivial pointer-backed iterator (ITensorItr), so
	// &(*begin()) gives direct contiguous float* access with zero copy.
	float *tensor_ptr = &(*clientImpl_->input_tensor->begin());
	if (tensor_ptr) {
		resize_y8_to_model_input(static_cast<const uint8_t *>(inputs[0]->GetBuffer()), tensor_ptr, 2);
	} else {
		resize_y8_to_model_input(static_cast<const uint8_t *>(inputs[0]->GetBuffer()), clientImpl_->model_input.data(), 2);
		std::copy(clientImpl_->model_input.begin(), clientImpl_->model_input.end(), clientImpl_->input_tensor->begin());
	}
	const auto t1 = Clock::now();
	zdl::DlSystem::TensorMap output_map;
	if (!clientImpl_->snpe->execute(clientImpl_->input_tensor.get(), output_map)) {
		__android_log_print(ANDROID_LOG_ERROR, "Cv10SnpeHiai", "SNPE HTP inference failed");
		return AI_FAILED;
	}
	const auto t2 = Clock::now();
	if (!write_head(output_map.getTensor("hand_head_0"), outputs[0].get(), 18, 22, 30, clientImpl_->output_scratch) ||
	    !write_head(output_map.getTensor("hand_head_1"), outputs[1].get(), 18, 11, 15, clientImpl_->output_scratch)) {
		return AI_FAILED;
	}
	const auto t3 = Clock::now();
	const double resize_ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
	const double exec_ms = std::chrono::duration<double, std::milli>(t2 - t1).count();
	const double post_ms = std::chrono::duration<double, std::milli>(t3 - t2).count();
	const double total_ms = resize_ms + exec_ms + post_ms;
	clientImpl_->resize_ms_sum += resize_ms;
	clientImpl_->exec_ms_sum += exec_ms;
	clientImpl_->post_ms_sum += post_ms;
	if (total_ms > clientImpl_->max_total_ms) clientImpl_->max_total_ms = total_ms;
	if (((clientImpl_->inference_count + 1) % 100u) == 0u) {
		__android_log_print(ANDROID_LOG_INFO, "Cv10SnpeHiai",
		                    "HTP timing n=%u avg_ms resize=%.2f exec=%.2f post=%.2f total=%.2f max=%.2f",
		                    clientImpl_->inference_count + 1,
		                    clientImpl_->resize_ms_sum / 100.0,
		                    clientImpl_->exec_ms_sum / 100.0,
		                    clientImpl_->post_ms_sum / 100.0,
		                    (clientImpl_->resize_ms_sum + clientImpl_->exec_ms_sum + clientImpl_->post_ms_sum) / 100.0,
		                    clientImpl_->max_total_ms);
		clientImpl_->resize_ms_sum = 0.0;
		clientImpl_->exec_ms_sum = 0.0;
		clientImpl_->post_ms_sum = 0.0;
		clientImpl_->max_total_ms = 0.0;
	}
#ifndef NDEBUG
	if (clientImpl_->inference_count < 3 && !clientImpl_->diagnostic_dir.empty()) {
		for (size_t i = 0; i < outputs.size(); ++i) {
			const auto &output = outputs[i];
			if (!output || !output->GetBuffer()) continue;
			std::string diagnostic_path = clientImpl_->diagnostic_dir + "/hiai-output-"
			                              + std::to_string(clientImpl_->inference_count) + "-"
			                              + std::to_string(i) + ".fp16";
			std::ofstream capture(diagnostic_path, std::ios::binary);
			capture.write(static_cast<const char *>(output->GetBuffer()), output->GetSize());
			if (capture) __android_log_print(ANDROID_LOG_INFO, "Cv10SnpeHiai", "Saved diagnostic output: %s",
			                                diagnostic_path.c_str());
		}
	}
#endif
	if (clientImpl_->inference_count < 3) {
		__android_log_print(ANDROID_LOG_INFO, "Cv10SnpeHiai", "Completed HTP hand inference %u",
		                    clientImpl_->inference_count + 1);
	}
	++clientImpl_->inference_count;
	return AI_SUCCESS;
}

AIStatus
AiModelMngerClient::CheckModelCompatibility(AiModelDescription &, bool &compatible)
{
	compatible = true;
	return AI_SUCCESS;
}

AIStatus
AiModelMngerClient::GetModelAippPara(const std::string &, std::vector<std::shared_ptr<AippPara>> &)
{
	return AI_INVALID_API;
}

AIStatus
AiModelMngerClient::GetModelAippPara(const std::string &, uint32_t, std::vector<std::shared_ptr<AippPara>> &)
{
	return AI_INVALID_API;
}

char *AiModelMngerClient::GetVersion()
{
	static char version[] = "CV10-SNPE-HiAI-compat-0.1";
	return version;
}

AIStatus
AiModelMngerClient::UnLoadModel()
{
	if (!clientImpl_) return AI_SUCCESS;
	std::lock_guard<std::mutex> lock(clientImpl_->mutex);
	clientImpl_->input_tensor.reset();
	clientImpl_->snpe.reset();
	clientImpl_->container.reset();
	return AI_SUCCESS;
}

extern "C" __attribute__((visibility("default"))) void
cv10_hiai_compat_set_dlc_path(const char *path, const char *compat_path);

extern "C" __attribute__((visibility("default"))) void
cv10_hiai_compat_set_dlc_path(const char *path, const char *compat_path)
{
	std::lock_guard<std::mutex> lock(hiai::model_path_mutex);
	hiai::model_path = path ? path : "";
	hiai::native_library_dir = compat_path ? compat_path : "";
	auto slash = hiai::native_library_dir.find_last_of('/');
	if (slash != std::string::npos) hiai::native_library_dir.resize(slash);
}

} // namespace hiai
