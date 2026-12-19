// SPDX-License-Identifier: GPL-3.0-or-later
#if defined(__ANDROID__) && defined(__aarch64__)
#include <jni.h>
#include <dlfcn.h>
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>
#include <poll.h>
#include <sys/system_properties.h>
#include <unistd.h>
#include <cerrno>
#include <android/log.h>
#endif

#if defined(__aarch64__) || defined(CV10_SLAM_HOST_TEST)

#include <array>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <new>
#include <shared_mutex>
#include <vector>

namespace {

constexpr size_t parameter_size = 0x840;
constexpr size_t hand_parameter_size = 0x1c38;
constexpr int image_width = 640;
constexpr int image_height = 480;
constexpr int image_bytes = image_width * image_height;
constexpr uint64_t max_hand_pose_age_ns = 250'000'000ULL;

constexpr char image_format[] = "fmt:yuv@res:480p@rot:0";
constexpr char stereo_format[] = "fmt:yuv@res:480p@rot:0@fmt:preyuv@res:480p@rot:0@fmt:feature@fmt:depth@rot:0";
constexpr char input_formats[] = "fmt:yuv@res:480p@rot:0;fmt:preyuv@res:480p@rot:0;fmt:feature;fmt:depth@rot:0;fmt:imu";
constexpr char output_formats[] = "fmt:pose@org:slam;fmt:predictpose@org:slam;fmt:cameraintrin@org:slam;"
                                  "fmt:pointcloud@org:slam;fmt:anchor@org:slam@type:update";

// These structures are the wire format of the OEM module's exported C interface.
struct Packet {
	char format[0x100] = {};
	uint64_t size;
	uint64_t timestamp_ns;
	void *payload;
	void *owner;

	template <size_t Length>
	Packet(const char (&type)[Length], uint64_t length, uint64_t time, void *contents, void *reference = nullptr)
	    : size(length), timestamp_ns(time), payload(contents), owner(reference)
	{
		static_assert(Length <= sizeof(format));
		std::memcpy(format, type, Length);
	}
};

static_assert(sizeof(Packet) == 0x120 && offsetof(Packet, owner) == 0x118);

struct Callbacks {
	void *context;
	int64_t (*set)(void *, const char *, size_t, const void *);
	int64_t (*get)(void *, const char *, size_t, void *);
	int (*retain)(void *, Packet *);
	int (*release)(void *, Packet *);
	int (*input)(void *, Packet *);
	int (*output)(void *, Packet *);
};

struct Module {
	uint64_t tag;
	const char *name;
	void *unused_10[2];
	void *(*create)(const char *, const char *);
	void (*destroy)(void *);
	int (*init)(void *);
	int (*start)(void *);
	void *unused_40[2];
	int (*stop)(void *);
	int (*deinit)(void *);
	int (*set)(void *, const char *, size_t, const void *);
	int (*get_value)(void *, const char *, size_t, void *);
	int (*push)(void *, Packet *);
	int (*get)(void *, Packet *);
	void *unused_80[4];
	void (*register_callbacks)(const Callbacks *);
	void (*unregister_callbacks)();
};

static_assert(offsetof(Module, create) == 0x20 && offsetof(Module, push) == 0x70 &&
              offsetof(Module, register_callbacks) == 0xa0);

struct PacketOwner {
	std::atomic<unsigned> references{1};
#if defined(CV10_SLAM_HOST_TEST)
	inline static std::atomic<int> live{0};
	PacketOwner() { live.fetch_add(1, std::memory_order_relaxed); }
	virtual ~PacketOwner() { live.fetch_sub(1, std::memory_order_relaxed); }
#else
	virtual ~PacketOwner() = default;
#endif
};

int
retain(void *, Packet *packet)
{
	if (!packet || !packet->owner) return -1;
	static_cast<PacketOwner *>(packet->owner)->references.fetch_add(1, std::memory_order_relaxed);
	return 0;
}

int
release(void *, Packet *packet)
{
	if (!packet || !packet->owner) return -1;
	auto *owner = static_cast<PacketOwner *>(packet->owner);
	if (owner->references.fetch_sub(1, std::memory_order_acq_rel) == 1) delete owner;
	return 0;
}

int
ignore_packet(void *, Packet *)
{
	return 0;
}

struct ImuPayload {
	uint32_t kind;
	uint32_t reserved_04 = 0;
	double seconds;
	float axes[3];
	uint32_t reserved_1c = 0;
};

static_assert(sizeof(ImuPayload) == 0x20 && offsetof(ImuPayload, axes) == 0x10);

struct Imu : PacketOwner {
	ImuPayload payload;
	Packet packet;

	Imu(uint32_t kind, uint64_t ns, float x, float y, float z)
	    : payload{kind, 0, ns / 1e9, {x, y, z}},
	      packet{"fmt:imu", sizeof(payload), ns, &payload, this}
	{}
};

struct ImagePayload {
	uint32_t total_size = 0x60 + image_bytes;
	uint32_t width = image_width;
	uint32_t height = image_height;
	uint32_t stride = image_width;
	uint32_t frame;
	uint32_t reserved_14 = 0;
	uint32_t a_frame;
	uint32_t reserved_1c = 0;
	uint64_t reserved_20 = 0;
	double seconds;
	uint64_t reserved_30 = 0;
	double exposure_seconds;
	uint64_t reserved_40 = 0;
	uint8_t *pixels;
	uint8_t reserved_50[0x10] = {};

	ImagePayload(uint32_t number, uint64_t ns, int exposure_us, uint8_t *samples, bool a_frame)
	    : frame(number), a_frame(a_frame), seconds(ns / 1e9), exposure_seconds(exposure_us / 1e6), pixels(samples)
	{}
};

static_assert(sizeof(ImagePayload) == 0x60 && offsetof(ImagePayload, pixels) == 0x48);

struct StereoPayload {
	uint32_t flags = 3;
	uint32_t count = 2;
	uint32_t types = 0x101;
	uint32_t reserved_0c = 0;
	Packet *images[2];
	uint8_t reserved_20[0x58] = {};
};

static_assert(sizeof(StereoPayload) == 0x78 && offsetof(StereoPayload, images) == 0x10);

struct Stereo : PacketOwner {
	uint8_t pixels[2][image_bytes];
	ImagePayload images[2];
	Packet leaves[2];
	StereoPayload payload;
	Packet packet;

	Stereo(uint64_t ns, uint32_t frame, int exposure_us, bool a_frame = true)
	    : images{{frame, ns, exposure_us, pixels[0], a_frame}, {frame, ns, exposure_us, pixels[1], a_frame}},
	      leaves{{image_format, sizeof(ImagePayload), ns, &images[0], this},
	             {image_format, sizeof(ImagePayload), ns, &images[1], this}},
	      payload{3, 2, 0x101, 0, {&leaves[0], &leaves[1]}},
	      packet{stereo_format, sizeof(payload), ns, &payload, this}
	{}
};

int64_t
set_config(void *, const char *, size_t, const void *)
{
	return 0;
}

struct Session {
	const Module *module = nullptr;
	void *instance = nullptr;
	bool registered = false;
	bool initialized = false;
	bool started = false;
	std::array<uint8_t, parameter_size> parameters;
	Callbacks callbacks{this, set_config, get_config, retain, release, ignore_packet, ignore_packet};

	static int64_t
	get_config(void *context, const char *key, size_t size, void *value)
	{
		if (!key || !value) return -1;
		if (size == 1 && std::strcmp(key, "HSDK_CONFIG_MANAGER_IMPL_GET_CHECK_VALID") == 0) {
			*static_cast<uint8_t *>(value) = 1;
			return 1;
		}
		const auto &parameters = static_cast<Session *>(context)->parameters;
		if (size == parameters.size() && std::strcmp(key, "HSDK_CONFIG_MANAGER_IMPL_GET_SLAM_PARAMS") == 0) {
			std::memcpy(value, parameters.data(), size);
			return size;
		}
		// The OEM Windows configuration also serves a 1024-byte saved runtime bias
		// block during create. Previous code returned -1 here, and the Android
		// libarvr_slam.so then failed at "prepare create module failed". Provide a
		// zero-filled block: all-zero bias means "no saved calibration offset",
		// the correct default for a fresh session.
		if (size == 1024 && std::strcmp(key, "HSDK_CONFIG_MANAGER_IMPL_GET_SLAM_BIAS_INFO") == 0) {
			std::memset(value, 0, size);
			return static_cast<int64_t>(size);
		}
		return -1;
	}

	const char *
	open(const Module *interface, int &status)
	{
		module = interface;
		if (!module || module->tag != 0x00000001abcd2012ULL || !module->name ||
		    std::strcmp(module->name, "SLAM") != 0 || !module->create || !module->destroy ||
		    !module->init || !module->start || !module->stop || !module->deinit || !module->push ||
		    !module->get || !module->register_callbacks || !module->unregister_callbacks) {
			return "Unsupported SLAM module interface";
		}

		module->register_callbacks(&callbacks);
		registered = true;
		instance = module->create(input_formats, output_formats);
		if (!instance) return "SLAM module could not create a session";
		status = module->init(instance);
		if (status != 0) return "SLAM init";
		initialized = true;
		status = module->start(instance);
		if (status != 0) return "SLAM start";
		started = true;
		return nullptr;
	}

	int
	close()
	{
		int stop_status = started ? module->stop(instance) : 0;
		int deinit_status = initialized ? module->deinit(instance) : 0;
		if (instance) module->destroy(instance);
		if (registered) module->unregister_callbacks();
		instance = nullptr;
		started = initialized = registered = false;
		return stop_status != 0 ? stop_status : deinit_status;
	}

	~Session() { close(); }

	int
	push_imu(uint32_t kind, uint64_t ns, float x, float y, float z)
	{
		auto *sample = new (std::nothrow) Imu(kind, ns, x, y, z);
		if (!sample) return -12;
		int result = module->push(instance, &sample->packet);
		release(nullptr, &sample->packet);
		return result;
	}

	int
	push_stereo(Stereo *stereo)
	{
		int result = module->push(instance, &stereo->packet);
		release(nullptr, &stereo->packet);
		return result;
	}

	int
	pose(uint8_t (&pose)[0x38], uint64_t ns = 0)
	{
		Packet packet("fmt:pose@org:slam", sizeof(pose), ns, pose);
		return module->get(instance, &packet);
	}
};

struct HandImuPayload {
	uint8_t valid = 1;
	char side;
	uint8_t padding[6] = {};
	uint64_t ns;
	float axes[6];
	float quaternion[4] = {1, 0, 0, 0};
};

struct HandImu : PacketOwner {
	HandImuPayload payload;
	Packet packet;

	HandImu(bool right, uint64_t ns, const std::array<float, 6> &axes)
	    : payload{1, right ? '1' : '0', {}, ns, {axes[0], axes[1], axes[2], axes[3], axes[4], axes[5]}},
	      packet{"fmt:imu@org:controller", sizeof(payload), ns, &payload, this}
	{}
};

struct HandStereoPayload {
	uint32_t count = 2;
	uint32_t padding = 0;
	std::vector<ImagePayload *> images;
	alignas(8) uint8_t head_pose[0x38];
	const Module *head_interface;
	void *head_instance;
};

struct HandStereo : PacketOwner {
	uint8_t pixels[2][image_bytes];
	ImagePayload images[2];
	HandStereoPayload payload;
	Packet packet;

	HandStereo(uint64_t ns, uint32_t frame, int exposure_us, const uint8_t (&head_pose)[0x38],
	           const Module *head_module, void *head_instance, bool a_frame = true)
	    : images{{frame, ns, exposure_us, pixels[0], a_frame}, {frame, ns, exposure_us, pixels[1], a_frame}},
	      payload{2, 0, {&images[0], &images[1]}, {}, head_module, head_instance},
	      packet{image_format, sizeof(payload), ns, &payload, this}
	{
		std::memcpy(payload.head_pose, head_pose, sizeof(payload.head_pose));
	}
};

struct HandPose {
	char side;
	uint8_t padding[3];
	uint32_t state;
	float position[3];
	float quaternion[4];
	uint8_t extra[0x30];
};

static_assert(sizeof(HandImuPayload) == 0x38 && offsetof(HandImuPayload, axes) == 0x10);
static_assert(sizeof(HandStereoPayload) == 0x68 && offsetof(HandStereoPayload, head_pose) == 0x20);
static_assert(sizeof(HandPose) == 0x54 && offsetof(HandPose, quaternion) == 0x14);

template <size_t Capacity>
struct HandPackets {
	std::array<Packet *, Capacity> pending{};

	bool
	hold(Packet &packet)
	{
		for (auto &slot : pending) {
			if (slot && static_cast<PacketOwner *>(slot->owner)->references.load(std::memory_order_acquire) == 1) {
				release(nullptr, slot);
				slot = nullptr;
			}
			if (!slot) {
				slot = &packet;
				return true;
			}
		}
		return false;
	}

	unsigned
	clear_after_shutdown()
	{
		unsigned unreleased = 0;
		for (auto &slot : pending) {
			if (!slot) continue;
			auto *owner = static_cast<PacketOwner *>(slot->owner);
			// Drop only our reference. The vendor may still hold one after
			// shutdown; deleting the owner here freed memory it later
			// released, and Scudo reported a corrupted chunk header on close.
			unreleased += owner->references.load(std::memory_order_acquire) > 1;
			release(nullptr, slot);
			slot = nullptr;
		}
		return unreleased;
	}
};

struct HandSession {
	const Module *module = nullptr;
	void *instance = nullptr;
	bool registered = false;
	bool initialized = false;
	bool started = false;
	std::array<uint8_t, hand_parameter_size> parameters;
	Callbacks callbacks{this, set_config, get_config, retain, release, ignore_packet, ignore_packet};
	HandPackets<512> imu_inputs;
	HandPackets<32> stereo_inputs;
	unsigned unreleased_inputs = 0;

	static int64_t
	get_config(void *context, const char *key, size_t size, void *value)
	{
		if (!key || !value) return -1;
		if (size == 1 && std::strcmp(key, "HSDK_CONFIG_MANAGER_IMPL_GET_CHECK_VALID") == 0) {
			*static_cast<uint8_t *>(value) = 1;
			return 1;
		}
		const auto &parameters = static_cast<HandSession *>(context)->parameters;
		if (size != parameters.size() || std::strcmp(key, "HSDK_CONFIG_MANAGER_IMPL_GET_VR_6_DOF_HANDLER_CONFIG") != 0) {
			return -1;
		}
		std::memcpy(value, parameters.data(), size);
		return size;
	}

	const char *
	open(const Module *interface, int &status, const char *model = nullptr)
	{
		module = interface;
		if (!module || module->tag != 0x00000001abcd2012ULL || !module->name ||
		    std::strcmp(module->name, "VR6Dof") != 0 || !module->create || !module->destroy ||
		    !module->init || !module->start || !module->stop || !module->deinit || !module->push ||
		    !module->get || !module->register_callbacks || !module->unregister_callbacks || (model && !module->set)) {
			return "Unsupported hand-tracking interface";
		}
		module->register_callbacks(&callbacks);
		registered = true;
		instance = module->create("fmt:yuv@res:480p@rot:0;fmt:imu@org:helmet;fmt:imu@org:controller;fmt:pose@org:slam",
		                          "fmt:pose@org:vr6dof");
		if (!instance) return "Hand tracking could not create a session";
		if (model) {
			status = module->set(instance, "fmt:ai_path@org:vr6dof", std::strlen(model), model);
			if (status < 0) return "Hand tracking model path";
		}
		status = module->init(instance);
		if (status != 0) return "Hand tracking init";
		initialized = true;
		status = module->start(instance);
		if (status != 0) return "Hand tracking start";
		started = true;
		return nullptr;
	}

	int
	close()
	{
		int stop_status = started ? module->stop(instance) : 0;
		int deinit_status = initialized ? module->deinit(instance) : 0;
		if (instance) module->destroy(instance);
		if (registered) module->unregister_callbacks();
		// The PC sample keeps a reference to its last queued frame after the workers have stopped.
		unreleased_inputs += imu_inputs.clear_after_shutdown() + stereo_inputs.clear_after_shutdown();
		instance = nullptr;
		started = initialized = registered = false;
		return stop_status != 0 ? stop_status : deinit_status;
	}

	~HandSession() { close(); }

	int
	push_imu(bool right, uint64_t ns, const std::array<float, 6> &axes)
	{
		auto *sample = new (std::nothrow) HandImu(right, ns, axes);
		if (!sample) return -12;
		return push(imu_inputs, sample->packet);
	}

	int
	push_stereo(HandStereo *stereo)
	{
		return push(stereo_inputs, stereo->packet);
	}

	template <size_t Capacity>
	int
	push(HandPackets<Capacity> &pool, Packet &packet)
	{
		if (pool.hold(packet)) return module->push(instance, &packet);
		release(nullptr, &packet);
		return -11;
	}

	int
	poses(std::vector<HandPose> &data, uint64_t ns)
	{
		if (data.size() != 2) data.resize(2);
		// The OEM runtime_service_module passes a libc++ vector<HandlerPose>
		// through HxrAlgorithmData::payload. The payload size is the vector
		// object size (0x18), not the size of the two element records.
		char format[] = "fmt:pose@org:vr6dof";
		Packet packet(format, sizeof(data), ns, &data);
		return module->get(instance, &packet);
	}
};

} // namespace
#endif

#if defined(__ANDROID__) && defined(__aarch64__)
#include <mutex>

namespace {

struct AndroidSession : Session {
	void *library = nullptr;

	~AndroidSession()
	{
		close();
		if (library) dlclose(library);
	}
};

struct AndroidHands : HandSession {
	static constexpr const char *names[] = {"libhiai_ir.so", "libhcl.so", "libhiai_hcl_model_runtime.so", "libVR6Dof.so"};
	std::array<void *, std::size(names)> libraries{};
	void *hiai_compat = nullptr;
	std::vector<HandPose> output;

	~AndroidHands()
	{
		close();
		for (auto library = libraries.rbegin(); library != libraries.rend(); ++library) {
			if (*library) dlclose(*library);
		}
		if (hiai_compat) dlclose(hiai_compat);
	}
};

// Official libctrl3dof.so AHRS module from the Huawei SDK APK. It exports the
// same Module interface as libVR6Dof (tag 0x1abcd2012, name "VrCtrl3Dof").
struct ThreeDofImuPayload {
	uint8_t valid = 1;
	uint8_t side;
	uint8_t padding[2] = {};
	float time_ms;
	float range = 25.0f;
	float values[9];
};

static_assert(sizeof(ThreeDofImuPayload) == 0x30 && offsetof(ThreeDofImuPayload, values) == 0x0c);

struct AndroidThreeDof {
	const Module *module = nullptr;
	void *instance = nullptr;
	void *library = nullptr;
	bool registered = false;
	bool initialized = false;
	bool started = false;
	std::array<uint8_t, 0x358> config{};
	std::vector<HandPose> output;
	Callbacks callbacks{this, set_config, get_config, ignore_packet, ignore_packet, ignore_packet, ignore_packet};

	static int64_t
	set_config(void *, const char *key, size_t size, const void *)
	{
		__android_log_print(ANDROID_LOG_INFO, "Cv10Kit3Dof", "set %s size=%zu", key ? key : "(null)", size);
		return 0;
	}

	static int64_t
	get_config(void *context, const char *key, size_t size, void *value)
	{
		__android_log_print(ANDROID_LOG_INFO, "Cv10Kit3Dof", "get %s size=%zu", key ? key : "(null)", size);
		if (!key || !value) return -1;
		if (std::strstr(key, "CHECK_VALID")) {
			if (size == 1) {
				*static_cast<uint8_t *>(value) = 1;
				return 1;
			}
			return -1;
		}
		if (std::strstr(key, "3_DOF_HANDLER_CONFIG") && size == 0x358) {
			std::memcpy(value, static_cast<AndroidThreeDof *>(context)->config.data(), size);
			return static_cast<int64_t>(size);
		}
		return -1;
	}

	const char *
	open(const char *path, int &status)
	{
		library = dlopen(path, RTLD_NOW | RTLD_LOCAL);
		if (!library) return dlerror();
		auto get_interface = reinterpret_cast<const Module *(*)()>(dlsym(library, "_Z30GetControllerThreeDoFInterfacev"));
		if (!get_interface) get_interface = reinterpret_cast<const Module *(*)()>(dlsym(library, "GetControllerThreeDoFInterface"));
		module = get_interface ? get_interface() : nullptr;
		if (!module || module->tag != 0x00000001abcd2012ULL || !module->name || std::strcmp(module->name, "CTRL3DOF") != 0 ||
		    !module->create || !module->destroy || !module->init || !module->start || !module->stop || !module->deinit ||
		    !module->push || !module->get || !module->register_callbacks || !module->unregister_callbacks) {
			return "Unsupported 3DoF interface";
		}
		module->register_callbacks(&callbacks);
		registered = true;
		instance = module->create("fmt:imu", "fmt:pose@org:vr3dof");
		if (!instance) return "3DoF create failed";
		status = module->init(instance);
		if (status != 0) return "3DoF init failed";
		initialized = true;
		status = module->start(instance);
		if (status != 0) return "3DoF start failed";
		started = true;
		return nullptr;
	}

	int
	push(bool right, uint64_t ns, const std::array<float, 6> &axes, int mx, int my, int mz)
	{
		ThreeDofImuPayload payload;
		payload.side = right ? 0x31 : 0x30;
		payload.time_ms = static_cast<float>(ns) / 1e6f;
		payload.values[0] = axes[0];
		payload.values[1] = axes[1];
		payload.values[2] = axes[2];
		payload.values[3] = axes[3];
		payload.values[4] = axes[4];
		payload.values[5] = axes[5];
		payload.values[6] = (mx - 32767.0f) * (100.0f / 1024.0f);
		payload.values[7] = (my - 32767.0f) * (100.0f / 1024.0f);
		payload.values[8] = (mz - 32767.0f) * (100.0f / 1024.0f);
		Packet packet("fmt:imu@org:controller", sizeof(payload), ns, &payload);
		return module->push(instance, &packet);
	}

	int
	poses(std::vector<HandPose> &data, uint64_t ns)
	{
		if (data.size() != 2) data.resize(2);
		Packet packet("fmt:pose@org:vr3dof", sizeof(data), ns, &data);
		return module->get(instance, &packet);
	}

	int
	close()
	{
		int result = 0;
		if (started && module && instance) result = module->stop(instance);
		started = false;
		if (initialized && module && instance) {
			int r = module->deinit(instance);
			if (!result) result = r;
		}
		initialized = false;
		if (instance && module && module->destroy) module->destroy(instance);
		instance = nullptr;
		if (registered && module && module->unregister_callbacks) module->unregister_callbacks();
		registered = false;
		if (library) dlclose(library);
		library = nullptr;
		module = nullptr;
		return result;
	}

	~AndroidThreeDof() { close(); }
};

// Separate per-module reader/writer locks allow concurrent push/get calls from
// the 1000 Hz HID thread and stereo frame consumers (matching OEM SlamState /
// VCtrlState, where PushIMU, PushImageData, and GetPosture run concurrently
// without external mutexes), while still serializing open() and close().
std::shared_mutex slam_lock;
std::shared_mutex hand_lock;
std::shared_mutex three_dof_lock;
std::string active_hand_dir;
std::unique_ptr<AndroidSession> active_session;
std::unique_ptr<AndroidHands> active_hands;
std::unique_ptr<AndroidThreeDof> active_three_dof;

struct UsbBulkRing {
	struct Slot {
		usbdevfs_urb urb{};
		std::vector<uint8_t> buffer;
		bool inflight = false;
	};
	int fd = -1;
	int endpoint = 0;
	int payload_size = 0;
	unsigned char urb_type = USBDEVFS_URB_TYPE_BULK;
	std::vector<std::unique_ptr<Slot>> slots;
	int inflight_count = 0;

	bool submit(Slot *slot)
	{
		std::memset(&slot->urb, 0, sizeof(slot->urb));
		slot->urb.type = urb_type;
		slot->urb.endpoint = static_cast<unsigned char>(endpoint);
		slot->urb.buffer = slot->buffer.data();
		slot->urb.buffer_length = payload_size;
		slot->urb.usercontext = slot;
		if (ioctl(fd, USBDEVFS_SUBMITURB, &slot->urb) == 0) {
			slot->inflight = true;
			inflight_count++;
			return true;
		}
		return false;
	}

	void close()
	{
		if (fd < 0) return;
		for (auto &slot : slots) {
			if (slot && slot->inflight) {
				ioctl(fd, USBDEVFS_DISCARDURB, &slot->urb);
			}
		}
		for (int attempt = 0; inflight_count > 0 && attempt < 100; ++attempt) {
			usbdevfs_urb *reaped = nullptr;
			while (ioctl(fd, USBDEVFS_REAPURBNDELAY, &reaped) == 0) {
				if (reaped && reaped->usercontext) {
					auto *slot = static_cast<Slot *>(reaped->usercontext);
					if (slot->inflight) {
						slot->inflight = false;
						inflight_count--;
					}
				}
			}
			if (errno == ENODEV || errno == EBADF || errno == EINVAL) break;
			if (inflight_count > 0) usleep(2000);
		}
		// Never free a buffer whose URB is still owned by the kernel.
		for (auto &slot : slots) {
			if (slot && slot->inflight) {
				slot.release();
			}
		}
		slots.clear();
		fd = -1;
	}

	~UsbBulkRing() { close(); }
};

void
throw_failure(JNIEnv *env, const char *message, int status = 0)
{
	char detail[512];
	if (status) {
		std::snprintf(detail, sizeof(detail), "%s returned %d", message, status);
		message = detail;
	}
	jclass error = env->FindClass("java/io/IOException");
	if (error) env->ThrowNew(error, message);
}

} // namespace

#define CV10_JNI(name) Java_org_freedesktop_monado_openxr_1runtime_Cv10KitSlam_##name

extern "C" JNIEXPORT jlong JNICALL
CV10_JNI(nativeOpen)(JNIEnv *env, jclass, jstring library, jbyteArray parameters)
{
	std::unique_lock<std::shared_mutex> lock(slam_lock);
	if (active_session || !library || !parameters || env->GetArrayLength(parameters) != parameter_size) {
		throw_failure(env, active_session ? "SLAM session is already open" : "Invalid SLAM configuration");
		return 0;
	}
	std::unique_ptr<AndroidSession> session(new (std::nothrow) AndroidSession);
	if (!session) {
		throw_failure(env, "Could not allocate SLAM session");
		return 0;
	}
	env->GetByteArrayRegion(parameters, 0, parameter_size, reinterpret_cast<jbyte *>(session->parameters.data()));
	if (env->ExceptionCheck()) return 0;
	const char *path = env->GetStringUTFChars(library, nullptr);
	if (!path) return 0;
	session->library = dlopen(path, RTLD_NOW | RTLD_LOCAL);
	if (!session->library) {
		throw_failure(env, dlerror());
		env->ReleaseStringUTFChars(library, path);
		return 0;
	}
	auto get_interface = reinterpret_cast<const Module *(*)()>(dlsym(session->library, "GetSlamInterface"));
	int status = 0;
	const char *error = session->open(get_interface ? get_interface() : nullptr, status);
	env->ReleaseStringUTFChars(library, path);
	if (error) {
		throw_failure(env, error, status);
		return 0;
	}
	active_session = std::move(session);
	return reinterpret_cast<jlong>(active_session.get());
}

extern "C" JNIEXPORT jint JNICALL
CV10_JNI(nativeImu)(JNIEnv *, jclass, jlong handle, jlong ns, jfloat ax, jfloat ay, jfloat az, jfloat gx, jfloat gy,
                  jfloat gz)
{
	std::shared_lock<std::shared_mutex> lock(slam_lock);
	auto *session = reinterpret_cast<Session *>(handle);
	if (!session || session != active_session.get() || ns <= 0) return -22;
	int accel = session->push_imu(0, ns, ax, ay, az);
	int gyro = session->push_imu(1, ns, gx, gy, gz);
	return accel != 0 ? accel : gyro;
}

extern "C" JNIEXPORT jint JNICALL
CV10_JNI(nativeStereo)(JNIEnv *env, jclass, jlong handle, jlong ns, jint frame, jint exposure, jboolean a_frame,
                      jbyteArray left, jbyteArray right)
{
	if (ns <= 0 || !left || !right || env->GetArrayLength(left) != image_bytes ||
	    env->GetArrayLength(right) != image_bytes) {
		return -22;
	}
	// Allocate and copy the 614 KB stereo planes outside slam_lock so 1000 Hz
	// head IMU pushes on the HID thread are never blocked by JNI array copies.
	auto *stereo = new (std::nothrow) Stereo(ns, frame, exposure, a_frame);
	if (!stereo) return -12;
	env->GetByteArrayRegion(left, 0, image_bytes, reinterpret_cast<jbyte *>(stereo->pixels[0]));
	if (!env->ExceptionCheck()) {
		env->GetByteArrayRegion(right, 0, image_bytes, reinterpret_cast<jbyte *>(stereo->pixels[1]));
	}
	if (env->ExceptionCheck()) {
		release(nullptr, &stereo->packet);
		return -22;
	}
	std::shared_lock<std::shared_mutex> lock(slam_lock);
	auto *session = reinterpret_cast<Session *>(handle);
	if (!session || session != active_session.get()) {
		release(nullptr, &stereo->packet);
		return -22;
	}
	return session->push_stereo(stereo);
}

extern "C" JNIEXPORT jint JNICALL
CV10_JNI(nativePose)(JNIEnv *env, jclass, jlong handle, jbyteArray destination)
{
	std::shared_lock<std::shared_mutex> lock(slam_lock);
	auto *session = reinterpret_cast<Session *>(handle);
	alignas(8) uint8_t pose[0x38] = {};
	if (!session || session != active_session.get() || !destination || env->GetArrayLength(destination) != sizeof(pose)) {
		return -22;
	}
	int status = session->pose(pose);
	env->SetByteArrayRegion(destination, 0, sizeof(pose), reinterpret_cast<const jbyte *>(pose));
	return status;
}

extern "C" JNIEXPORT jint JNICALL
CV10_JNI(nativeClose)(JNIEnv *, jclass, jlong handle)
{
	std::unique_lock<std::shared_mutex> slam_guard(slam_lock, std::defer_lock);
	std::unique_lock<std::shared_mutex> hand_guard(hand_lock, std::defer_lock);
	std::lock(slam_guard, hand_guard);
	if (!active_session || active_session.get() != reinterpret_cast<Session *>(handle)) return -22;
	active_hands.reset();
	int status = active_session->close();
	active_session.reset();
	return status;
}

extern "C" JNIEXPORT jint JNICALL
CV10_JNI(nativeUsbClearHalt)(JNIEnv *, jclass, jint fd, jint endpoint)
{
	if (fd < 0) return -22;
	unsigned int ep = static_cast<unsigned int>(endpoint);
	if (ioctl(fd, USBDEVFS_CLEAR_HALT, &ep) == 0) return 0;
	int err = errno;
	__android_log_print(ANDROID_LOG_WARN, "Cv10KitStereo",
	                    "USBDEVFS_CLEAR_HALT fd=%d ep=0x%02x failed errno=%d (%s)",
	                    fd, ep, err, std::strerror(err));
	return -err;
}

extern "C" JNIEXPORT jint JNICALL
CV10_JNI(nativeUsbReset)(JNIEnv *, jclass, jint fd)
{
	if (fd < 0) return -22;
	if (ioctl(fd, USBDEVFS_RESET, 0) == 0) {
		__android_log_print(ANDROID_LOG_INFO, "Cv10KitStereo",
		                    "USBDEVFS_RESET fd=%d succeeded", fd);
		return 0;
	}
	int err = errno;
	__android_log_print(ANDROID_LOG_WARN, "Cv10KitStereo",
	                    "USBDEVFS_RESET fd=%d failed errno=%d (%s)",
	                    fd, err, std::strerror(err));
	return -err;
}

static jlong
open_usb_ring(int fd, int endpoint, int payload_size, int depth, unsigned char urb_type, const char *tag)
{
	if (fd < 0 || payload_size <= 0 || payload_size > 1024 * 1024 || depth < 2 || depth > 32) return 0;
	auto ring = std::make_unique<UsbBulkRing>();
	ring->fd = fd;
	ring->endpoint = endpoint;
	ring->payload_size = payload_size;
	ring->urb_type = urb_type;
	ring->slots.reserve(static_cast<size_t>(depth));
	for (int i = 0; i < depth; ++i) {
		auto slot = std::make_unique<UsbBulkRing::Slot>();
		slot->buffer.resize(static_cast<size_t>(payload_size));
		if (!ring->submit(slot.get())) {
			int err = errno;
			__android_log_print(ANDROID_LOG_WARN, tag,
			                    "USBDEVFS_SUBMITURB type=%u slot=%d/%d ep=0x%02x size=%d failed errno=%d (%s)",
			                    urb_type, i, depth, endpoint, payload_size, err, std::strerror(err));
			break;
		}
		ring->slots.push_back(std::move(slot));
	}
	if (ring->inflight_count == 0) return 0;
	__android_log_print(ANDROID_LOG_INFO, tag,
	                    "USB async ring opened type=%u fd=%d ep=0x%02x payloadSize=%d inflight=%d",
	                    urb_type, fd, endpoint, payload_size, ring->inflight_count);
	return reinterpret_cast<jlong>(ring.release());
}

extern "C" JNIEXPORT jlong JNICALL
CV10_JNI(nativeUsbBulkRingOpen)(JNIEnv *, jclass, jint fd, jint endpoint, jint payload_size, jint depth)
{
	return open_usb_ring(fd, endpoint, payload_size, depth, USBDEVFS_URB_TYPE_BULK, "Cv10KitStereo");
}

extern "C" JNIEXPORT jlong JNICALL
CV10_JNI(nativeUsbInterruptRingOpen)(JNIEnv *, jclass, jint fd, jint endpoint, jint payload_size, jint depth)
{
	return open_usb_ring(fd, endpoint, payload_size, depth, USBDEVFS_URB_TYPE_INTERRUPT, "Cv10KitHid");
}

extern "C" JNIEXPORT jint JNICALL
CV10_JNI(nativeUsbBulkRingRead)(JNIEnv *env, jclass, jlong handle, jbyteArray destination, jint timeout_ms)
{
	auto *ring = reinterpret_cast<UsbBulkRing *>(handle);
	if (!ring || ring->fd < 0 || ring->inflight_count <= 0 || !destination) return -22;
	jsize cap = env->GetArrayLength(destination);
	if (cap < ring->payload_size) return -22;
	usbdevfs_urb *reaped = nullptr;
	if (ioctl(ring->fd, USBDEVFS_REAPURBNDELAY, &reaped) < 0) {
		if (errno != EAGAIN) return -errno;
		struct pollfd pfd { ring->fd, POLLOUT, 0 };
		int ready = poll(&pfd, 1, timeout_ms);
		if (ready == 0) return -ETIMEDOUT;
		if (ready < 0) return errno == EINTR ? -EINTR : -errno;
		if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) return -ENODEV;
		if (ioctl(ring->fd, USBDEVFS_REAPURBNDELAY, &reaped) < 0) {
			return errno == EAGAIN ? -ETIMEDOUT : -errno;
		}
	}
	if (!reaped || !reaped->usercontext) return -EIO;
	auto *slot = static_cast<UsbBulkRing::Slot *>(reaped->usercontext);
	if (slot->inflight) {
		slot->inflight = false;
		ring->inflight_count--;
	}
	int status = reaped->status;
	int length = reaped->actual_length;
	int result = status == 0 ? length : (status < 0 ? status : -EIO);
	if (result > 0) {
		if (result > cap) result = cap;
		env->SetByteArrayRegion(destination, 0, result, reinterpret_cast<const jbyte *>(slot->buffer.data()));
		if (env->ExceptionCheck()) result = -22;
	}
	// Re-submit immediately to keep the kernel xHCI ring full.
	if (status != -ENOENT && status != -ESHUTDOWN && status != -ENODEV) {
		if (!ring->submit(slot)) {
			int err = errno;
			if (result >= 0) result = -err;
		}
	}
	return result;
}

extern "C" JNIEXPORT void JNICALL
CV10_JNI(nativeUsbBulkRingClose)(JNIEnv *, jclass, jlong handle)
{
	auto *ring = reinterpret_cast<UsbBulkRing *>(handle);
	if (!ring) return;
	ring->close();
	delete ring;
}

#define CV10_HAND_JNI(name) Java_org_freedesktop_monado_openxr_1runtime_Cv10KitHands_##name

extern "C" JNIEXPORT jlong JNICALL
CV10_HAND_JNI(nativeOpen)(JNIEnv *env, jclass, jstring directory, jstring model, jstring dlc, jstring compat,
							 jbyteArray parameters)
{
	std::unique_lock<std::shared_mutex> lock(hand_lock);
	if (active_hands || !directory || !model || !dlc || !compat || !parameters ||
	    env->GetArrayLength(parameters) != hand_parameter_size) {
		throw_failure(env, active_hands ? "Hand tracking is already open" : "Invalid hand tracking configuration");
		return 0;
	}
	std::unique_ptr<AndroidHands> hands(new (std::nothrow) AndroidHands);
	if (!hands) {
		throw_failure(env, "Could not allocate a hand tracking session");
		return 0;
	}
	env->GetByteArrayRegion(parameters, 0, hand_parameter_size, reinterpret_cast<jbyte *>(hands->parameters.data()));
	if (env->ExceptionCheck()) return 0;
	const char *compat_path = env->GetStringUTFChars(compat, nullptr);
	const char *dlc_path = env->GetStringUTFChars(dlc, nullptr);
	if (!compat_path || !dlc_path) {
		if (compat_path) env->ReleaseStringUTFChars(compat, compat_path);
		if (dlc_path) env->ReleaseStringUTFChars(dlc, dlc_path);
		return 0;
	}
	hands->hiai_compat = dlopen(compat_path, RTLD_NOW | RTLD_GLOBAL);
	if (!hands->hiai_compat) {
		throw_failure(env, dlerror());
		env->ReleaseStringUTFChars(compat, compat_path);
		env->ReleaseStringUTFChars(dlc, dlc_path);
		return 0;
	}
	auto set_dlc_path = reinterpret_cast<void (*)(const char *, const char *)>(
	    dlsym(hands->hiai_compat, "cv10_hiai_compat_set_dlc_path"));
	if (!set_dlc_path) {
		const char *failure = dlerror();
		throw_failure(env, failure ? failure : "SNPE HiAI adapter is missing its model-path entry point");
		env->ReleaseStringUTFChars(compat, compat_path);
		env->ReleaseStringUTFChars(dlc, dlc_path);
		return 0;
	}
	set_dlc_path(dlc_path, compat_path);
	env->ReleaseStringUTFChars(compat, compat_path);
	env->ReleaseStringUTFChars(dlc, dlc_path);
	const char *root = env->GetStringUTFChars(directory, nullptr);
	if (!root) return 0;
	active_hand_dir = root;
	for (size_t i = 0; i < hands->libraries.size(); ++i) {
		char path[512];
		int size = std::snprintf(path, sizeof(path), "%s/%s", root, AndroidHands::names[i]);
		if (size < 0 || static_cast<size_t>(size) >= sizeof(path)) {
			throw_failure(env, "Hand tracking module path is too long");
			break;
		}
		hands->libraries[i] = dlopen(path, RTLD_NOW | RTLD_LOCAL);
		if (!hands->libraries[i]) {
			throw_failure(env, dlerror());
			break;
		}
	}
	env->ReleaseStringUTFChars(directory, root);
	if (env->ExceptionCheck()) return 0;
	const char *model_path = env->GetStringUTFChars(model, nullptr);
	if (!model_path) return 0;
	auto get_interface = reinterpret_cast<const Module *(*)()>(dlsym(hands->libraries.back(), "GetVR6DofInterface"));
	int status = 0;
	const char *error = hands->open(get_interface ? get_interface() : nullptr, status, model_path);
	env->ReleaseStringUTFChars(model, model_path);
	if (error) {
		throw_failure(env, error, status);
		return 0;
	}
	active_hands = std::move(hands);
	return reinterpret_cast<jlong>(active_hands.get());
}

extern "C" JNIEXPORT jint JNICALL
CV10_HAND_JNI(nativeImu)(JNIEnv *, jclass, jlong handle, jboolean right, jlong ns, jfloat ax, jfloat ay, jfloat az,
                       jfloat gx, jfloat gy, jfloat gz)
{
	std::shared_lock<std::shared_mutex> lock(hand_lock);
	if (!active_hands || active_hands.get() != reinterpret_cast<AndroidHands *>(handle) || ns <= 0) return -22;
	return active_hands->push_imu(right, ns, {ax, ay, az, gx, gy, gz});
}

extern "C" JNIEXPORT jint JNICALL
CV10_HAND_JNI(nativeStereo)(JNIEnv *env, jclass, jlong handle, jlong ns, jint frame, jint exposure, jboolean a_frame,
                           jbyteArray left, jbyteArray right, jbyteArray supplied_pose)
{
	jsize left_size = left ? env->GetArrayLength(left) : -1;
	jsize right_size = right ? env->GetArrayLength(right) : -1;
	if (ns <= 0 || left_size != image_bytes || right_size != image_bytes) {
		return -22;
	}
	alignas(8) uint8_t pose[0x38] = {};
	const Module *head_module = nullptr;
	void *head_instance = nullptr;
	if (supplied_pose) {
		if (env->GetArrayLength(supplied_pose) != sizeof(pose)) return -22;
		env->GetByteArrayRegion(supplied_pose, 0, sizeof(pose), reinterpret_cast<jbyte *>(pose));
		if (env->ExceptionCheck()) return -22;
	} else {
		std::shared_lock<std::shared_mutex> lock(slam_lock);
		if (!active_session) return 1;
		head_module = active_session->module;
		head_instance = active_session->instance;
		int pose_status = active_session->pose(pose, ns);
		if (pose_status != 0) {
			static std::atomic<uint32_t> logged_pose_misses{0};
			if (logged_pose_misses.fetch_add(1, std::memory_order_relaxed) < 8) {
				__android_log_print(ANDROID_LOG_INFO, "Cv10HandSdkProbe",
				                    "head pose lookup=%d ns=%lld", pose_status, static_cast<long long>(ns));
			}
			pose_status = active_session->pose(pose);
			if (pose_status != 0) return 1;
			double pose_seconds = 0.0;
			std::memcpy(&pose_seconds, pose, sizeof(pose_seconds));
			if (!(pose_seconds > 0.0)) return 1;
			uint64_t pose_ns = static_cast<uint64_t>(pose_seconds * 1e9);
			uint64_t requested_ns = static_cast<uint64_t>(ns);
			uint64_t delta_ns = pose_ns > requested_ns ? pose_ns - requested_ns : requested_ns - pose_ns;
			if (delta_ns > max_hand_pose_age_ns) {
				static std::atomic<uint32_t> logged_stale_poses{0};
				if (logged_stale_poses.fetch_add(1, std::memory_order_relaxed) < 8) {
					__android_log_print(ANDROID_LOG_INFO, "Cv10HandSdkProbe",
					                    "latest head pose too far ns=%lld pose_ns=%llu delta_ns=%llu",
					                    static_cast<long long>(ns), static_cast<unsigned long long>(pose_ns),
					                    static_cast<unsigned long long>(delta_ns));
				}
				return 1;
			}
			static std::atomic<uint32_t> logged_pose_fallbacks{0};
			if (logged_pose_fallbacks.fetch_add(1, std::memory_order_relaxed) < 8) {
				__android_log_print(ANDROID_LOG_INFO, "Cv10HandSdkProbe",
				                    "using latest head pose age_ns=%llu", static_cast<unsigned long long>(delta_ns));
			}
		}
		uint32_t state0 = 0, state1 = 0;
		std::memcpy(&state0, &pose[0x8], sizeof(state0));
		std::memcpy(&state1, &pose[0xc], sizeof(state1));
		float position[3] = {}, quaternion[4] = {};
		std::memcpy(position, &pose[0x10], sizeof(position));
		std::memcpy(quaternion, &pose[0x1c], sizeof(quaternion));
		float quaternion_norm = 0.0f;
		for (float component : quaternion) quaternion_norm += component * component;
		if (!state0 || !state1 || !std::isfinite(position[0]) || !std::isfinite(position[1]) ||
		    !std::isfinite(position[2]) || !(quaternion_norm > 0.9f && quaternion_norm < 1.1f)) {
			static std::atomic<uint32_t> logged_invalid_poses{0};
			if (logged_invalid_poses.fetch_add(1, std::memory_order_relaxed) < 8) {
				__android_log_print(ANDROID_LOG_INFO, "Cv10HandSdkProbe",
				                    "head pose invalid ns=%lld state=%u/%u marker=%u qnorm=%f",
				                    static_cast<long long>(ns), state0, state1, pose[0x30], quaternion_norm);
			}
			return 1;
		}
		if (!pose[0x30]) {
			pose[0x30] = 1;
			static std::atomic<uint32_t> logged_pose_markers{0};
			if (logged_pose_markers.fetch_add(1, std::memory_order_relaxed) < 8) {
				__android_log_print(ANDROID_LOG_INFO, "Cv10HandSdkProbe",
				                    "marked valid SLAM pose for HandSDK ns=%lld", static_cast<long long>(ns));
			}
		}
	}
	try {
		auto *stereo = new HandStereo(ns, frame, exposure, pose, head_module, head_instance, a_frame);
		env->GetByteArrayRegion(left, 0, image_bytes, reinterpret_cast<jbyte *>(stereo->pixels[0]));
		if (!env->ExceptionCheck()) {
			env->GetByteArrayRegion(right, 0, image_bytes, reinterpret_cast<jbyte *>(stereo->pixels[1]));
		}
		if (!env->ExceptionCheck()) {
			// On-demand one-shot stereo calibration dump (zero overhead unless
			// debug.cv10.dump_cam changes to a new non-empty token via adb setprop).
			static std::atomic<uint32_t> dump_check_counter{0};
			if ((dump_check_counter.fetch_add(1, std::memory_order_relaxed) & 7u) == 0u) {
				char token[PROP_VALUE_MAX] = {};
				if (__system_property_get("debug.cv10.dump_cam", token) > 0 && token[0] != '\0' && token[0] != '0') {
					static std::mutex dump_lock;
					static std::string last_token;
					std::lock_guard<std::mutex> dl(dump_lock);
					if (last_token != token && !active_hand_dir.empty()) {
						last_token = token;
						std::string base = active_hand_dir + "/cv10_calib";
						if (FILE *fl = std::fopen((base + "_L.y8").c_str(), "wb")) {
							std::fwrite(stereo->pixels[0], 1, image_bytes, fl);
							std::fclose(fl);
						}
						if (FILE *fr = std::fopen((base + "_R.y8").c_str(), "wb")) {
							std::fwrite(stereo->pixels[1], 1, image_bytes, fr);
							std::fclose(fr);
						}
						if (FILE *fp = std::fopen((base + "_head.bin").c_str(), "wb")) {
							std::fwrite(pose, 1, sizeof(pose), fp);
							std::fclose(fp);
						}
						__android_log_print(ANDROID_LOG_INFO, "Cv10CamCalib",
						                    "dumped stereo token=%s dir=%s ns=%lld frame=%d exp=%d a_frame=%d",
						                    token, active_hand_dir.c_str(), static_cast<long long>(ns), frame, exposure,
						                    a_frame ? 1 : 0);
					}
				}
			}
			std::shared_lock<std::shared_mutex> lock(hand_lock);
			if (!active_hands || active_hands.get() != reinterpret_cast<AndroidHands *>(handle)) {
				release(nullptr, &stereo->packet);
				return -22;
			}
			int result = active_hands->push_stereo(stereo);
			if (result != 0) {
				static std::atomic<uint32_t> logged_errors{0};
				if (logged_errors.fetch_add(1, std::memory_order_relaxed) < 8) {
					uint32_t state0 = 0, state1 = 0;
					std::memcpy(&state0, &pose[0x8], sizeof(state0));
					std::memcpy(&state1, &pose[0xc], sizeof(state1));
					__android_log_print(ANDROID_LOG_WARN, "Cv10HandSdkProbe",
					                    "vendor stereo push=%d ns=%lld frame=%d exposure_us=%d a_frame=%d head=%u/%u marker=%u",
					                    result, static_cast<long long>(ns), frame, exposure, a_frame ? 1 : 0,
					                    state0, state1, pose[0x30]);
				}
			}
			return result;
		}
		release(nullptr, &stereo->packet);
		return -22;
	} catch (const std::bad_alloc &) {
		return -12;
	}
}

extern "C" JNIEXPORT jint JNICALL
CV10_HAND_JNI(nativePoses)(JNIEnv *env, jclass, jlong handle, jlong ns, jbyteArray destination)
{
	std::shared_lock<std::shared_mutex> lock(hand_lock);
	jsize destination_size = destination ? env->GetArrayLength(destination) : -1;
	if (!active_hands || active_hands.get() != reinterpret_cast<AndroidHands *>(handle) || ns <= 0 || !destination ||
	    destination_size != 2 * sizeof(HandPose)) {
		static std::atomic<uint32_t> logged_invalid{0};
		if (logged_invalid.fetch_add(1, std::memory_order_relaxed) < 8) {
			__android_log_print(ANDROID_LOG_ERROR, "Cv10HandSdkProbe",
			                    "nativePoses invalid valid=%d ns=%lld size=%d expected=%zu",
			                    active_hands && active_hands.get() == reinterpret_cast<AndroidHands *>(handle),
			                    static_cast<long long>(ns), destination_size, 2 * sizeof(HandPose));
		}
		return -22;
	}
	try {
		std::vector<HandPose> output(2);
		int status = active_hands->poses(output, ns);
		if (output.size() != 2) return -22;
		env->SetByteArrayRegion(destination, 0, 2 * sizeof(HandPose),
		                        reinterpret_cast<const jbyte *>(output.data()));
		return status;
	} catch (const std::bad_alloc &) {
		return -12;
	}
}

extern "C" JNIEXPORT jint JNICALL
CV10_HAND_JNI(nativeClose)(JNIEnv *, jclass, jlong handle)
{
	std::unique_lock<std::shared_mutex> lock(hand_lock);
	if (!active_hands || active_hands.get() != reinterpret_cast<AndroidHands *>(handle)) return -22;
	int status = active_hands->close();
	active_hands.reset();
	return status;
}

#define CV10_3DOF_JNI(name) Java_org_freedesktop_monado_openxr_1runtime_Cv10KitThreeDof_##name

extern "C" JNIEXPORT jlong JNICALL
CV10_3DOF_JNI(nativeOpen)(JNIEnv *env, jclass, jstring library, jbyteArray config)
{
	std::unique_lock<std::shared_mutex> lock(three_dof_lock);
	if (active_three_dof || !library || !config || env->GetArrayLength(config) != 0x358) {
		throw_failure(env, active_three_dof ? "3DoF session is already open" : "Invalid 3DoF configuration");
		return 0;
	}
	const char *path = env->GetStringUTFChars(library, nullptr);
	if (!path) return 0;
	std::unique_ptr<AndroidThreeDof> module(new (std::nothrow) AndroidThreeDof);
	if (module) {
		env->GetByteArrayRegion(config, 0, 0x358, reinterpret_cast<jbyte *>(module->config.data()));
		if (env->ExceptionCheck()) {
			env->ReleaseStringUTFChars(library, path);
			return 0;
		}
	}
	int status = 0;
	const char *error = module ? module->open(path, status) : "Could not allocate 3DoF session";
	env->ReleaseStringUTFChars(library, path);
	if (error) {
		throw_failure(env, error, status);
		return 0;
	}
	active_three_dof = std::move(module);
	return reinterpret_cast<jlong>(active_three_dof.get());
}

extern "C" JNIEXPORT jint JNICALL
CV10_3DOF_JNI(nativePush)(JNIEnv *, jclass, jlong handle, jboolean right, jlong ns, jfloat ax, jfloat ay, jfloat az,
                          jfloat gx, jfloat gy, jfloat gz, jint mx, jint my, jint mz)
{
	std::shared_lock<std::shared_mutex> lock(three_dof_lock);
	if (!active_three_dof || active_three_dof.get() != reinterpret_cast<AndroidThreeDof *>(handle) || ns <= 0) return -22;
	std::array<float, 6> axes = {ax, ay, az, gx, gy, gz};
	return active_three_dof->push(right == JNI_TRUE, static_cast<uint64_t>(ns), axes, mx, my, mz);
}

extern "C" JNIEXPORT jint JNICALL
CV10_3DOF_JNI(nativePose)(JNIEnv *env, jclass, jlong handle, jlong ns, jbyteArray destination)
{
	std::shared_lock<std::shared_mutex> lock(three_dof_lock);
	jsize size = destination ? env->GetArrayLength(destination) : -1;
	if (!active_three_dof || active_three_dof.get() != reinterpret_cast<AndroidThreeDof *>(handle) || ns <= 0 ||
	    !destination || size != 2 * sizeof(HandPose)) {
		return -22;
	}
	try {
		std::vector<HandPose> output(2);
		int status = active_three_dof->poses(output, static_cast<uint64_t>(ns));
		if (status != 0 || output.size() < 2) return status != 0 ? status : -22;
		env->SetByteArrayRegion(destination, 0, 2 * sizeof(HandPose),
		                        reinterpret_cast<const jbyte *>(output.data()));
		return 0;
	} catch (const std::bad_alloc &) {
		return -12;
	}
}

extern "C" JNIEXPORT jint JNICALL
CV10_3DOF_JNI(nativeClose)(JNIEnv *, jclass, jlong handle)
{
	std::unique_lock<std::shared_mutex> lock(three_dof_lock);
	if (!active_three_dof || active_three_dof.get() != reinterpret_cast<AndroidThreeDof *>(handle)) return -22;
	int status = active_three_dof->close();
	active_three_dof.reset();
	return status;
}

extern "C" JNIEXPORT jint JNICALL
CV10_3DOF_JNI(nativeSelfTest)(JNIEnv *env, jclass, jstring library, jbyteArray config)
{
	std::unique_lock<std::shared_mutex> lock(three_dof_lock);
	if (!library || !config || env->GetArrayLength(config) != 0x358) return -22;
	const char *path = env->GetStringUTFChars(library, nullptr);
	if (!path) return 0;
	AndroidThreeDof module;
	env->GetByteArrayRegion(config, 0, 0x358, reinterpret_cast<jbyte *>(module.config.data()));
	int status = 0;
	const char *error = module.open(path, status);
	env->ReleaseStringUTFChars(library, path);
	if (error) {
		__android_log_print(ANDROID_LOG_WARN, "Cv10Kit3Dof", "self-test open failed: %s (%d)", error, status);
		return status;
	}
	std::vector<HandPose> poses(2);
	for (int axis = 0; axis < 3; axis++) {
		AndroidThreeDof fresh;
		env->GetByteArrayRegion(config, 0, 0x358, reinterpret_cast<jbyte *>(fresh.config.data()));
		int freshStatus = 0;
		const char *freshError = fresh.open(path, freshStatus);
		if (freshError) {
			__android_log_print(ANDROID_LOG_WARN, "Cv10Kit3Dof", "fresh open failed: %s", freshError);
			return freshStatus;
		}
		for (int i = 1; i <= 100; i++) {
			uint64_t ns = static_cast<uint64_t>(i) * 10'000'000ULL;
			std::array<float, 6> axes = {0.0f, 0.0f, 9.8f, 0.0f, 0.0f, 0.0f};
			axes[3 + axis] = 0.5f;
			fresh.push(false, ns, axes, 32767, 32767, 32767);
			if (i == 25 || i == 50 || i == 100) {
				int result = fresh.poses(poses, ns);
				__android_log_print(ANDROID_LOG_INFO, "Cv10Kit3Dof", "self-test axis=%d i=%d get=%d e0 q=%.3f,%.3f,%.3f,%.3f e1 q=%.3f,%.3f,%.3f,%.3f",
				                    axis, i, result, poses[0].quaternion[0], poses[0].quaternion[1],
				                    poses[0].quaternion[2], poses[0].quaternion[3], poses[1].quaternion[0],
				                    poses[1].quaternion[1], poses[1].quaternion[2], poses[1].quaternion[3]);
			}
		}
		fresh.close();
	}
	module.close();
	return 0;
}
#endif
