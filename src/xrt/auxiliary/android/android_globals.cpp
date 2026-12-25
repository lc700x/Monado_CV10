// Copyright 2020, Collabora, Ltd.
// SPDX-License-Identifier: BSL-1.0
/*!
 * @file
 * @brief  Functions for Android-specific global state.
 * @author Rylie Pavlik <rylie.pavlik@collabora.com>
 * @ingroup aux_android
 */

#include "android_globals.h"

#include <android/native_window.h>
#include <atomic>
#include <mutex>
#include <stddef.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <utility>
#include <wrap/android.app.h>

/*!
 * @todo Do we need locking here?
 */
static struct
{
	struct _JavaVM *vm = nullptr;
	jni::Object activity = {};
	jni::Object context = {};
} android_globals;

static std::mutex window_mutex;
static std::atomic<const uint8_t *> imported_model{nullptr};

const uint8_t *
android_globals_get_cv10_model(void)
{
	return imported_model.load(std::memory_order_acquire);
}

void
android_globals_load_cv10_model(int fd)
{
	if (fd < 0) {
		return;
	}
	struct stat info;
	void *bytes = MAP_FAILED;
	if (fstat(fd, &info) == 0 && S_ISREG(info.st_mode) && info.st_size == CV10_IMPORTED_MODEL_LENGTH) {
		bytes = mmap(nullptr, CV10_IMPORTED_MODEL_LENGTH, PROT_READ, MAP_PRIVATE, fd, 0);
	}
	close(fd);
	if (bytes == MAP_FAILED) {
		return;
	}
	const uint8_t *expected = nullptr;
	if (!imported_model.compare_exchange_strong(expected, static_cast<const uint8_t *>(bytes))) {
		munmap(bytes, CV10_IMPORTED_MODEL_LENGTH);
	}
}
static ANativeWindow *cached_window = nullptr;
static std::atomic<int> cv10_ipd_mm{0};
static std::atomic<int64_t> cv10_home_time_ns{0};

int64_t
android_globals_get_cv10_home_time_ns(void)
{
	return cv10_home_time_ns.load(std::memory_order_relaxed);
}

void
android_globals_set_cv10_home_time_ns(int64_t time_ns)
{
	cv10_home_time_ns.store(time_ns, std::memory_order_relaxed);
}
static std::atomic<int> cv10_render_eye_size{0};
static std::atomic<bool> cv10_enhanced_render_mode{false};
static std::atomic<int> cv10_fps_cap{0};

int
android_globals_get_cv10_ipd_mm(void)
{
	return cv10_ipd_mm.load(std::memory_order_relaxed);
}

void
android_globals_set_cv10_ipd_mm(int ipd_mm)
{
	cv10_ipd_mm.store(ipd_mm, std::memory_order_relaxed);
}

int
android_globals_get_cv10_render_eye_size(void)
{
	return cv10_render_eye_size.load(std::memory_order_relaxed);
}

bool
android_globals_get_cv10_enhanced_render_mode(void)
{
	return cv10_enhanced_render_mode.load(std::memory_order_relaxed);
}

int
android_globals_get_cv10_fps_cap(void)
{
	return cv10_fps_cap.load(std::memory_order_relaxed);
}

void
android_globals_set_cv10_render_settings(int render_eye_size, bool enhanced_render_mode, int fps_cap)
{
	cv10_fps_cap.store(fps_cap, std::memory_order_relaxed);
	cv10_render_eye_size.store(render_eye_size, std::memory_order_relaxed);
	cv10_enhanced_render_mode.store(enhanced_render_mode, std::memory_order_relaxed);
}

void
android_globals_store_vm_and_activity(struct _JavaVM *vm, void *activity)
{
	jni::init(vm);
	android_globals.vm = vm;
	android_globals.activity = jni::Object((jobject)activity);
}

void
android_globals_store_vm_and_context(struct _JavaVM *vm, void *context)
{
	jni::init(vm);
	android_globals.vm = vm;
	android_globals.context = jni::Object((jobject)context);
	if (android_globals_is_instance_of_activity(vm, context)) {
		android_globals.activity = jni::Object((jobject)context);
	}
}

bool
android_globals_is_instance_of_activity(struct _JavaVM *vm, void *obj)
{
	jni::init(vm);

	auto activity_cls = jni::Class(wrap::android::app::Activity::getTypeName());
	return JNI_TRUE == jni::env()->IsInstanceOf((jobject)obj, activity_cls.getHandle());
}

void
android_globals_store_window(struct _ANativeWindow *window)
{
	ANativeWindow *previous;
	{
		std::lock_guard<std::mutex> lock(window_mutex);
		previous = std::exchange(cached_window, reinterpret_cast<ANativeWindow *>(window));
	}
	if (previous != nullptr) {
		ANativeWindow_release(previous);
	}
}

struct _ANativeWindow *
android_globals_acquire_window()
{
	std::lock_guard<std::mutex> lock(window_mutex);
	if (cached_window != nullptr) {
		ANativeWindow_acquire(cached_window);
	}
	return reinterpret_cast<struct _ANativeWindow *>(cached_window);
}

void
android_globals_clear_window(struct _ANativeWindow *window)
{
	ANativeWindow *previous = nullptr;
	{
		std::lock_guard<std::mutex> lock(window_mutex);
		if (cached_window == reinterpret_cast<ANativeWindow *>(window)) {
			previous = std::exchange(cached_window, nullptr);
		}
	}
	if (previous != nullptr) {
		ANativeWindow_release(previous);
	}
}

struct _JavaVM *
android_globals_get_vm()
{
	return android_globals.vm;
}

void *
android_globals_get_activity()
{
	return android_globals.activity.getHandle();
}

void *
android_globals_get_context()
{
	return android_globals.context.isNull() ? android_globals.activity.getHandle()
	                                        : android_globals.context.getHandle();
}
