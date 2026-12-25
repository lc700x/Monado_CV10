// SPDX-License-Identifier: GPL-3.0-or-later
#include <stdbool.h>
#include <stdatomic.h>
#include "cv10_device.h"
#include "cv10_pose_models.h"
#include "android/android_custom_surface.h"
#include "android/android_globals.h"
#include "math/m_api.h"
#include "math/m_imu_3dof.h"
#include "math/m_predict.h"
#include "math/m_relation_history.h"
#include "os/os_threading.h"
#include "os/os_time.h"
#include "util/u_debug.h"
#include "util/u_device.h"
#include "util/u_distortion_mesh.h"
#include "util/u_logging.h"
#include "util/u_tracking_origin.h"
#include <jni.h>
#include <stdio.h>
#include <math.h>

#define CV10_KIT_HEAD_POSE_HOLD_NS 30000000000LL
// Head position prediction: how far past a sample to extrapolate, and how old a sample may be to do so.
#define CV10_HEAD_PREDICT_NS 100000000LL

DEBUG_GET_ONCE_BOOL_OPTION(cv10_head_predict, "CV10_HEAD_PREDICT", true)

static const float cv10_eye_panel_meters = 0.0384f;
static const float cv10_fov_degrees = 95.0f;

struct cv10_device
{
	struct xrt_device base;
	struct os_thread_helper worker;
	struct m_relation_history *history;
	struct m_imu_3dof fusion;
	struct os_thread_helper kit_worker;
	struct m_relation_history *kit_history;
	// Protected by kit_worker: keep the last optical position and the IMU-to-optical rotation after a loss.
	struct xrt_vec3 kit_fallback_position;
	struct xrt_quat kit_fallback_rotation;
	// Low-rate SLAM supplies position; the glasses IMU supplies the high-rate
	// orientation. This is the left-multiplied alignment from IMU to SLAM.
	struct xrt_quat kit_imu_alignment;
	bool kit_imu_alignment_valid;
	bool kit_fallback_used;
	bool use_kit;
	bool cinema;
	_Atomic float eye_height;
	_Atomic int wear_state;
};

static xrt_result_t
cv10_update_inputs(struct xrt_device *xdev)
{
	struct cv10_device *d = (struct cv10_device *)xdev;
	const int state = atomic_load_explicit(&d->wear_state, memory_order_relaxed);
	struct xrt_input *wear = &xdev->inputs[1];
	if (wear->active != (state >= 0) || wear->value.boolean != (state == 1)) {
		wear->timestamp = os_monotonic_get_ns();
	}
	wear->active = state >= 0;
	wear->value.boolean = state == 1;
	return XRT_SUCCESS;
}

static bool
jni_error(JNIEnv *env)
{
	if (!(*env)->ExceptionCheck(env)) return false;
	(*env)->ExceptionDescribe(env);
	(*env)->ExceptionClear(env);
	return true;
}

jclass
cv10_load_java_class(JNIEnv *env, jobject context, const char *class_name)
{
	jclass ctx_class = (*env)->GetObjectClass(env, context);
	if (!ctx_class) return NULL;
	jmethodID get_loader = (*env)->GetMethodID(env, ctx_class, "getClassLoader", "()Ljava/lang/ClassLoader;");
	if (!get_loader) return NULL;
	jobject loader = (*env)->CallObjectMethod(env, context, get_loader);
	if (jni_error(env) || !loader) return NULL;
	jclass loader_class = (*env)->GetObjectClass(env, loader);
	if (!loader_class) return NULL;
	jmethodID load = (*env)->GetMethodID(env, loader_class, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
	if (!load) return NULL;
	jstring name = (*env)->NewStringUTF(env, class_name);
	if (!name) return NULL;
	return (jclass)(*env)->CallObjectMethod(env, loader, load, name);
}

static bool
cv10_kit_query(const char *method_name, bool with_context)
{
	JavaVM *vm = (JavaVM *)android_globals_get_vm();
	jobject context = android_globals_get_context();
	JNIEnv *env = NULL;
	if (!vm || !context) return false;
	bool attached = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_EDETACHED;
	if (attached && (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return false;
	bool requested = false;
	if (env && (*env)->PushLocalFrame(env, 16) == JNI_OK) {
		jclass cls = cv10_load_java_class(env, context, CV10_KIT_TRACKING_SERVICE);
		if (!jni_error(env) && cls) {
			const char *signature = with_context ? "(Landroid/content/Context;)Z" : "()Z";
			jmethodID method = (*env)->GetStaticMethodID(env, cls, method_name, signature);
			if (method) {
				requested = with_context ? (*env)->CallStaticBooleanMethod(env, cls, method, context)
				                         : (*env)->CallStaticBooleanMethod(env, cls, method);
			}
			if (jni_error(env)) requested = false;
		}
		(*env)->PopLocalFrame(env, NULL);
	}
	if (env) jni_error(env);
	if (attached) (*vm)->DetachCurrentThread(vm);
	return requested;
}

bool
cv10_kit_mode(const char *method_name)
{
	return cv10_kit_query(method_name, false);
}

bool
cv10_kit_connected(void)
{
	return cv10_kit_query("kitConnected", true);
}

bool
cv10_fixed_view(const struct xrt_device *head)
{
	return ((const struct cv10_device *)head)->cinema;
}

static float
cv10_kit_height(JNIEnv *env, jclass cls)
{
	jmethodID read_height = (*env)->GetStaticMethodID(env, cls, "fallbackEyeHeight", "()F");
	if (!jni_error(env) && read_height) {
		float height = (*env)->CallStaticFloatMethod(env, cls, read_height);
		if (!jni_error(env) && height >= 0.50f && height <= 2.50f) return height;
	}
	return CV10_DEFAULT_EYE_HEIGHT_M;
}

bool
cv10_kit_six_dof_capable(void)
{
	JavaVM *vm = (JavaVM *)android_globals_get_vm();
	jobject context = android_globals_get_context();
	JNIEnv *env = NULL;
	if (!vm || !context) return false;
	bool attached = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_EDETACHED;
	if (attached && (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return false;
	bool capable = false;
	if (env && (*env)->PushLocalFrame(env, 16) == JNI_OK) {
		jclass cls = cv10_load_java_class(env, context, CV10_KIT_TRACKING_SERVICE);
		if (!jni_error(env) && cls) {
			jmethodID method =
			    (*env)->GetStaticMethodID(env, cls, "sixDofCapable", "(Landroid/content/Context;)Z");
			if (method) capable = (*env)->CallStaticBooleanMethod(env, cls, method, context);
			if (jni_error(env)) capable = false;
		}
		(*env)->PopLocalFrame(env, NULL);
	}
	if (env) jni_error(env);
	if (attached) (*vm)->DetachCurrentThread(vm);
	return capable;
}

int
cv10_controller_layout(bool kit_capable)
{
	JavaVM *vm = (JavaVM *)android_globals_get_vm();
	jobject context = android_globals_get_context();
	JNIEnv *env = NULL;
	if (!vm || !context) return CV10_LAYOUT_PHONE_CF20;
	bool attached = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_EDETACHED;
	if (attached && (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return CV10_LAYOUT_PHONE_CF20;
	int layout = CV10_LAYOUT_PHONE_CF20;
	if (env && (*env)->PushLocalFrame(env, 16) == JNI_OK) {
		jclass cls = cv10_load_java_class(env, context, CV10_CONTROLLER_CONFIG);
		if (!jni_error(env) && cls) {
			jmethodID method = (*env)->GetStaticMethodID(env, cls, "controllerLayout",
			                                             "(Landroid/content/Context;Z)I");
			if (method) {
				int result = (*env)->CallStaticIntMethod(env, cls, method, context, (jboolean)kit_capable);
				if (!jni_error(env) && result >= CV10_LAYOUT_KIT_PAIR && result <= CV10_LAYOUT_PHONE_CF20) {
					layout = result;
				}
			}
			if (jni_error(env)) layout = CV10_LAYOUT_PHONE_CF20;
		}
		(*env)->PopLocalFrame(env, NULL);
	}
	if (env) jni_error(env);
	if (attached) (*vm)->DetachCurrentThread(vm);
	return layout;
}

static void *
cv10_kit_worker(void *ptr)
{
	struct cv10_device *d = ptr;
	JavaVM *vm = (JavaVM *)android_globals_get_vm();
	jobject context = android_globals_get_context();
	JNIEnv *env = NULL;
	if (!vm || !context || (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return NULL;
	jclass cls = cv10_load_java_class(env, context, CV10_KIT_TRACKING_SERVICE);
	if (jni_error(env) || !cls) goto done;
	jmethodID read = (*env)->GetStaticMethodID(env, cls, "readPose", "([F)J");
	if (jni_error(env) || !read) goto done;
	jclass system_class = (*env)->FindClass(env, "java/lang/System");
	if (jni_error(env) || !system_class) goto done;
	jmethodID java_nano_time = (*env)->GetStaticMethodID(env, system_class, "nanoTime", "()J");
	if (jni_error(env) || !java_nano_time) goto done;
	// The tracking service places the controllers with the head orientation the app is
	// rendered with. Without head SLAM that relation only exists here, in the USB-IMU
	// history, so forward every new sample to it.
	jmethodID head_orientation = (*env)->GetStaticMethodID(env, cls, "setHeadOrientation", "(FFFF)V");
	jni_error(env);
	jfloatArray buffer = (*env)->NewFloatArray(env, 13);
	if (!buffer) goto done;
	float height = cv10_kit_height(env, cls);
	os_thread_helper_lock(&d->kit_worker);
	d->kit_fallback_position.y = height;
	os_thread_helper_unlock(&d->kit_worker);

	int64_t previous = 0, last_head = 0, last_java_now = 0, last_native_pose = 0;
	int64_t java_to_native_offset = 0, last_clock_log = 0;
	struct xrt_quat correction = {0, 0, 0, 1};
	const struct xrt_quat identity = {0, 0, 0, 1};
	while (os_thread_helper_is_running(&d->kit_worker)) {
		if (head_orientation && d->history) {
			int64_t head_ns = 0;
			struct xrt_space_relation head;
			memset(&head, 0, sizeof(head));
			if (m_relation_history_get_latest(d->history, &head_ns, &head) && head_ns != last_head) {
				const struct xrt_quat *q = &head.pose.orientation;
				(*env)->CallStaticVoidMethod(env, cls, head_orientation, (jfloat)q->x, (jfloat)q->y,
				                             (jfloat)q->z, (jfloat)q->w);
				if (jni_error(env)) head_orientation = NULL;
				last_head = head_ns;
			}
		}
		int64_t time_ns = (*env)->CallStaticLongMethod(env, cls, read, buffer);
		if (jni_error(env)) break;
		if (time_ns > previous) {
			jlong java_now_value = (*env)->CallStaticLongMethod(env, system_class, java_nano_time);
			if (jni_error(env) || java_now_value <= 0) break;
			int64_t java_now = (int64_t)java_now_value;
			int64_t native_now = os_monotonic_get_ns();
			int64_t observed_offset = native_now - java_now;
			if (!last_java_now || observed_offset < java_to_native_offset) {
				java_to_native_offset = observed_offset;
			} else {
				int64_t drift = (java_now - last_java_now) / 1000;
				int64_t correction = observed_offset - java_to_native_offset;
				java_to_native_offset += correction < drift ? correction : drift;
			}
			int64_t native_pose_ns = time_ns + java_to_native_offset;
			if (native_pose_ns <= last_native_pose) native_pose_ns = last_native_pose + 1;
			float v[13];
			(*env)->GetFloatArrayRegion(env, buffer, 0, 13, v);
			if (jni_error(env)) break;
			struct xrt_space_relation relation = XRT_SPACE_RELATION_ZERO;
			relation.pose.position = (struct xrt_vec3){v[0], v[1], v[2]};
			relation.pose.orientation = (struct xrt_quat){v[3], v[4], v[5], v[6]};
			relation.relation_flags = XRT_SPACE_RELATION_ORIENTATION_VALID_BIT |
			                          XRT_SPACE_RELATION_ORIENTATION_TRACKED_BIT |
			                          XRT_SPACE_RELATION_POSITION_VALID_BIT |
			                          XRT_SPACE_RELATION_POSITION_TRACKED_BIT;
			struct xrt_space_relation imu;
			enum m_relation_history_result imu_result = m_relation_history_get(d->history, native_pose_ns, &imu);
			os_thread_helper_lock(&d->kit_worker);
			d->kit_fallback_position = relation.pose.position;
			bool aligned = imu_result == M_RELATION_HISTORY_RESULT_EXACT ||
			               imu_result == M_RELATION_HISTORY_RESULT_INTERPOLATED;
			if (d->kit_fallback_used && aligned) {
				// Match the orientation actually seen during fallback, at this sample time.
				struct xrt_quat from, inverse_kit;
				math_quat_rotate(&d->kit_fallback_rotation, &imu.pose.orientation, &from);
				math_quat_invert(&relation.pose.orientation, &inverse_kit);
				math_quat_rotate(&from, &inverse_kit, &correction);
			}
			d->kit_fallback_used = false;
			// Decay only the world-frame alignment error. Live head turns pass through.
			float angle = 2.0f * acosf(fminf(1.0f, fabsf(correction.w)));
			if (angle > 0.0007f) {
				float dt = previous ? fminf(0.025f, (native_pose_ns - last_native_pose) * 1e-9f) : 0.0f;
				float weight = fminf(1.0f - expf(-dt / 0.14f), dt * 0.55f / angle);
				struct xrt_quat start = correction, raw = relation.pose.orientation;
				math_quat_slerp(&start, &identity, weight, &correction);
				math_quat_rotate(&correction, &raw, &relation.pose.orientation);
			} else {
				correction = identity;
			}
			// Parallax supplies world-space velocities. Legacy providers leave
			// the extended part of the zero-initialized Java array untouched.
			struct xrt_vec3 omega = {v[7], v[8], v[9]};
			struct xrt_vec3 linear = {v[10], v[11], v[12]};
			if (omega.x || omega.y || omega.z) {
				math_quat_rotate_vec3(&correction, &omega, &relation.angular_velocity);
				relation.relation_flags |= XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT;
			}
			if (debug_get_bool_option_cv10_head_predict() && (linear.x || linear.y || linear.z)) {
				relation.linear_velocity = linear;
				relation.relation_flags |= XRT_SPACE_RELATION_LINEAR_VELOCITY_VALID_BIT;
			}
			if (aligned) {
				struct xrt_quat inverse_imu, target;
				math_quat_invert(&imu.pose.orientation, &inverse_imu);
				math_quat_rotate(&relation.pose.orientation, &inverse_imu, &target);
				math_quat_normalize(&target);
				if (!d->kit_imu_alignment_valid) {
					d->kit_imu_alignment = target;
					d->kit_imu_alignment_valid = true;
					U_LOG_I("CV10 kit IMU orientation latched to SLAM reference");
				} else {
					// Continuously cancel slow glasses USB-IMU yaw drift against visual SLAM
					// so world-locked windows (e.g. Wolvic) do not drift over time, while
					// keeping fast head turns 100% on the low-latency 1000 Hz glasses IMU.
					float dot = d->kit_imu_alignment.x * target.x + d->kit_imu_alignment.y * target.y +
					            d->kit_imu_alignment.z * target.z + d->kit_imu_alignment.w * target.w;
					float drift_angle = 2.0f * acosf(fminf(1.0f, fabsf(dot)));
					if (drift_angle >= 0.60f) {
						// Large step (e.g. USB-IMU reset or SLAM session reopen):
						// re-latch immediately so head orientation cannot stay stuck wrong.
						d->kit_imu_alignment = target;
						U_LOG_I("CV10 kit IMU orientation re-latched (step=%.1f deg)",
						        drift_angle * 180.0f / (float)M_PI);
					} else if (drift_angle > 0.0005f) {
						float dt = previous ? fminf(0.10f, fmaxf(0.0f, (native_pose_ns - last_native_pose) * 1e-9f)) : 0.0f;
						float alpha = 1.0f - expf(-dt / 1.5f);
						struct xrt_quat start = d->kit_imu_alignment;
						math_quat_slerp(&start, &target, alpha, &d->kit_imu_alignment);
						math_quat_normalize(&d->kit_imu_alignment);
					}
				}
				d->kit_fallback_rotation = d->kit_imu_alignment;
			}
			os_thread_helper_unlock(&d->kit_worker);
			m_relation_history_push(d->kit_history, &relation, native_pose_ns);
			if (native_now - last_clock_log >= 2000000000LL) {
				const struct xrt_vec3 *v3 = &relation.linear_velocity;
				U_LOG_I("CV10 SLAM clock bridge offset=%.1f ms pose_age=%.1f ms head_speed=%.3f m/s",
				        java_to_native_offset * 1e-6, (native_now - native_pose_ns) * 1e-6,
				        sqrtf(v3->x * v3->x + v3->y * v3->y + v3->z * v3->z));
				last_clock_log = native_now;
			}
			previous = time_ns;
			last_java_now = java_now;
			last_native_pose = native_pose_ns;
		} else if (time_ns == 0 && previous != 0) {
			m_relation_history_clear(d->kit_history);
			previous = 0;
			correction = identity;
			os_thread_helper_lock(&d->kit_worker);
			d->kit_imu_alignment_valid = false;
			os_thread_helper_unlock(&d->kit_worker);
		}
		os_nanosleep(4000000);
	}
done:
	m_relation_history_clear(d->kit_history);
	jni_error(env);
	(*vm)->DetachCurrentThread(vm);
	return NULL;
}

static void *
cv10_worker(void *ptr)
{
	struct cv10_device *d = ptr;
	JavaVM *vm = (JavaVM *)android_globals_get_vm();
	jobject context = android_globals_get_context();
	JNIEnv *env = NULL;
	if (!vm || !context || (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) {
		U_LOG_E("CV10 JNI context unavailable");
		return NULL;
	}
	jclass cls = cv10_load_java_class(env, context, "org.freedesktop.monado.openxr_runtime.Cv10UsbReader");
	if (jni_error(env) || !cls) goto done;
	jmethodID ctor = (*env)->GetMethodID(env, cls, "<init>", "(Landroid/content/Context;)V");
	if (!ctor) goto done;
	jmethodID read = (*env)->GetMethodID(env, cls, "read", "([F)J");
	if (!read) goto done;
	jmethodID close = (*env)->GetMethodID(env, cls, "close", "()V");
	if (!close) goto done;
	jfloatArray output = (*env)->NewFloatArray(env, 7);
	if (!output) goto done;
	jobject reader = (*env)->NewObject(env, cls, ctor, context);
	if (jni_error(env) || !reader) goto done;
	if (d->cinema) {
		// Latch height before publishing the first IMU sample, including after USB reconnects.
		jclass kit = cv10_load_java_class(env, context, CV10_KIT_TRACKING_SERVICE);
		if (!jni_error(env) && kit)
			atomic_store_explicit(&d->eye_height, cv10_kit_height(env, kit), memory_order_relaxed);
	}
	jclass sim = cv10_load_java_class(env, context, "org.freedesktop.monado.openxr_runtime.Cv10SimulationSettings");
	jmethodID head_sample = jni_error(env) || !sim ? NULL :
	    (*env)->GetStaticMethodID(env, sim, "headSample", "(Landroid/content/Context;JFFFF)F");
	jni_error(env);

	int64_t previous = 0, offset = 0, last_mapped = 0, last_log = 0;
	int64_t last_calibration_sample = 0;
	unsigned long long sample_count = 0;
	float peak_rad_s = 0;
	while (os_thread_helper_is_running(&d->worker)) {
		int64_t sample_ns = (*env)->CallLongMethod(env, reader, read, output);
		if (jni_error(env)) break;
		if (sample_ns == 0) continue;
		if (sample_ns < 0 || (previous && (sample_ns <= previous || sample_ns - previous > 50000000))) {
			m_relation_history_clear(d->history);
			m_imu_3dof_reset(&d->fusion);
			if (d->kit_history) {
				os_thread_helper_lock(&d->kit_worker);
				d->kit_imu_alignment_valid = false;
				os_thread_helper_unlock(&d->kit_worker);
			}
			previous = 0;
			last_mapped = 0;
			peak_rad_s = 0;
			last_log = 0;
			if (sample_ns < 0) {
				atomic_store_explicit(&d->wear_state, -1, memory_order_relaxed);
				continue;
			}
		}
		float values[7];
		(*env)->GetFloatArrayRegion(env, output, 0, 7, values);
		if (jni_error(env)) break;
		atomic_store_explicit(&d->wear_state, (int)values[6], memory_order_relaxed);
		const int64_t arrival = os_monotonic_get_ns();
		const int64_t observed_offset = arrival - sample_ns;
		// A USB arrival bounds sample time from above. Follow the low-latency
		// envelope, allowing gradual clock drift without integrating USB jitter.
		if (!previous || observed_offset < offset) offset = observed_offset;
		else {
			int64_t drift = (sample_ns - previous) / 1000;
			offset += observed_offset - offset < drift ? observed_offset - offset : drift;
		}
		int64_t mapped = sample_ns + offset;
		if (mapped <= last_mapped) mapped = last_mapped + 1;
		const struct xrt_vec3 accel = {values[0], values[1], values[2]};
		const struct xrt_vec3 gyro = {values[3], values[4], values[5]};
		m_imu_3dof_update(&d->fusion, sample_ns, &accel, &gyro);
		struct xrt_space_relation rel = XRT_SPACE_RELATION_ZERO;
		rel.pose.orientation = d->fusion.rot;
		math_quat_rotate_vec3(&rel.pose.orientation, &gyro, &rel.angular_velocity);
		rel.relation_flags = XRT_SPACE_RELATION_ORIENTATION_VALID_BIT | XRT_SPACE_RELATION_ORIENTATION_TRACKED_BIT |
		                     XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT | XRT_SPACE_RELATION_POSITION_VALID_BIT;
		m_relation_history_push(d->history, &rel, mapped);
		if (head_sample && !d->use_kit && !d->cinema && arrival - last_calibration_sample >= 20000000) {
			struct xrt_quat q = rel.pose.orientation;
			jfloat height = (*env)->CallStaticFloatMethod(env, sim, head_sample, context, (jlong)mapped,
			                                            (jdouble)q.x, (jdouble)q.y, (jdouble)q.z, (jdouble)q.w);
			if (jni_error(env)) head_sample = NULL;
			else atomic_store_explicit(&d->eye_height, height, memory_order_relaxed);
			last_calibration_sample = arrival;
		}
		if (!previous) U_LOG_I("CV10 3DoF tracking initialized from USB, first mapped sample %lld ns", (long long)mapped);
		sample_count++;
		float speed = sqrtf(gyro.x*gyro.x + gyro.y*gyro.y + gyro.z*gyro.z);
		if (speed > peak_rad_s) peak_rad_s = speed;
		if (arrival - last_log >= 2000000000) {
			U_LOG_I("CV10 USB pose samples=%llu q_xyzw=(%.4f,%.4f,%.4f,%.4f) "
			        "gyro_rad_s=(%.3f,%.3f,%.3f) peak_rad_s=%.3f",
			        sample_count, rel.pose.orientation.x, rel.pose.orientation.y, rel.pose.orientation.z,
			        rel.pose.orientation.w, gyro.x, gyro.y, gyro.z, peak_rad_s);
			last_log = arrival;
			peak_rad_s = 0;
		}
		previous = sample_ns;
		last_mapped = mapped;
	}
	(*env)->CallVoidMethod(env, reader, close);
done:
	atomic_store_explicit(&d->wear_state, -1, memory_order_relaxed);
	jni_error(env);
	(*vm)->DetachCurrentThread(vm);
	return NULL;
}

static xrt_result_t
cv10_pose(struct xrt_device *xdev, enum xrt_input_name name, int64_t at_ns, struct xrt_space_relation *out)
{
	struct cv10_device *d = (struct cv10_device *)xdev;
	*out = (struct xrt_space_relation)XRT_SPACE_RELATION_ZERO;
	out->pose.orientation.w = 1;
	if (name != XRT_INPUT_GENERIC_HEAD_POSE) return XRT_ERROR_INPUT_UNSUPPORTED;
	int64_t latest = 0;
	struct xrt_space_relation last;
	int64_t now = os_monotonic_get_ns();
	// Hold the last world position through automatic SLAM session recovery.
	// Java continues exposing that sample for the same interval while the IMU
	// supplies live orientation, preventing OpenXR local-space jumps.
	if (d->kit_history && m_relation_history_get_latest(d->kit_history, &latest, &last) &&
	    now - latest <= CV10_KIT_HEAD_POSE_HOLD_NS) {
		// The stock SLAM produces a visual position only every ~180ms. Keep
		// the position source on that history, but take orientation from the
		// 100Hz glasses IMU so the view does not freeze between visual poses.
		int64_t kit_query = at_ns > 0 ? at_ns : latest;
		if (kit_query > latest + CV10_HEAD_PREDICT_NS) kit_query = latest + CV10_HEAD_PREDICT_NS;
		struct xrt_space_relation kit = last;
		struct xrt_space_relation historic;
		if (now - latest > CV10_HEAD_PREDICT_NS) {
			// Stale: hold the position rather than carry an old velocity forward.
			kit.relation_flags &= ~XRT_SPACE_RELATION_LINEAR_VELOCITY_VALID_BIT;
		} else if (m_relation_history_get(d->kit_history, kit_query, &historic) !=
		           M_RELATION_HISTORY_RESULT_INVALID) {
			kit = historic;
		}
		*out = kit;
		if (now - latest > 1000000000LL) {
			// The held position remains usable as a stable reference, but no
			// longer claim that the visual tracker is actively tracking it.
			out->relation_flags &= ~XRT_SPACE_RELATION_POSITION_TRACKED_BIT;
		}
		if (d->history) {
			int64_t imu_latest = 0;
			struct xrt_space_relation imu_last;
			if (m_relation_history_get_latest(d->history, &imu_latest, &imu_last) && now - imu_latest <= 250000000) {
				int64_t imu_query = at_ns > 0 ? at_ns : imu_latest;
				if (imu_query > imu_latest + 50000000) imu_query = imu_latest + 50000000;
				struct xrt_space_relation imu_at;
				if (m_relation_history_get(d->history, imu_query, &imu_at) != M_RELATION_HISTORY_RESULT_INVALID) {
					struct xrt_quat alignment;
					bool alignment_valid;
					os_thread_helper_lock(&d->kit_worker);
					alignment = d->kit_imu_alignment;
					alignment_valid = d->kit_imu_alignment_valid;
					os_thread_helper_unlock(&d->kit_worker);
					if (alignment_valid) {
						math_quat_rotate(&alignment, &imu_at.pose.orientation, &out->pose.orientation);
						math_quat_normalize(&out->pose.orientation);
						if ((imu_at.relation_flags & XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT) != 0) {
							math_quat_rotate_vec3(&alignment, &imu_at.angular_velocity, &out->angular_velocity);
							out->relation_flags |= XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT;
						}
					}
				}
			}
		}
		return XRT_SUCCESS;
	}
	if (!m_relation_history_get_latest(d->history, &latest, &last) || now - latest > 250000000)
		return XRT_SUCCESS;
	// Cap prediction even if a client requests a distant future pose.
	int64_t query = at_ns > latest + 50000000 ? latest + 50000000 : at_ns;
	if (m_relation_history_get(d->history, query, out) != M_RELATION_HISTORY_RESULT_INVALID) {
		if (d->kit_history) {
			struct xrt_quat rotation;
			os_thread_helper_lock(&d->kit_worker);
			out->pose.position = d->kit_fallback_position;
			rotation = d->kit_fallback_rotation;
			d->kit_fallback_used = true;
			os_thread_helper_unlock(&d->kit_worker);
			struct xrt_quat orientation = out->pose.orientation;
			struct xrt_vec3 angular_velocity = out->angular_velocity;
			math_quat_rotate(&rotation, &orientation, &out->pose.orientation);
			math_quat_rotate_vec3(&rotation, &angular_velocity, &out->angular_velocity);
			out->relation_flags |= XRT_SPACE_RELATION_POSITION_VALID_BIT;
			out->relation_flags &= ~XRT_SPACE_RELATION_POSITION_TRACKED_BIT;
		} else {
			float eye_height = atomic_load_explicit(&d->eye_height, memory_order_relaxed);
			// Cv10SimulationSettings.headSample returns negative height for a fixed head origin.
			if (d->cinema || eye_height < 0.0f) {
				out->pose.position = (struct xrt_vec3){0, fabsf(eye_height), 0};
			} else {
				cv10_head_model_apply(eye_height, out);
			}
		}
	}
	return XRT_SUCCESS;
}

static void
cv10_destroy(struct xrt_device *xdev)
{
	struct cv10_device *d = (struct cv10_device *)xdev;
	if (d->kit_history) {
		os_thread_helper_destroy(&d->kit_worker);
		m_relation_history_destroy(&d->kit_history);
	}
	os_thread_helper_destroy(&d->worker);
	m_relation_history_destroy(&d->history);
	m_imu_3dof_close(&d->fusion);
	u_device_free(xdev);
}

static xrt_result_t
cv10_compute_distortion(struct xrt_device *xdev, uint32_t view, float u, float v, struct xrt_uv_triplet *out)
{
	// Halliday/CV10 optics from the stock P40 runtime. One panel pixel is 24 um.
	static const float radius_meters[3] = {0.01807f, 0.01800f, 0.01787f};
	static const float coefficients[] = {0.9989f, 0.3699f, -0.4853f, 2.306f, -3.277f, 1.604f};
	const float scale_at_unit_radius = 1.5165f;
	const float pixel_meters = cv10_eye_panel_meters / 1600.0f;

	// The compositor supplies eye-oriented UVs. OEM tangent directions use Y up.
	const float x = (u - 0.5f) * cv10_eye_panel_meters + (view == 0 ? pixel_meters : 0.0f);
	const float y = (0.5f - v) * cv10_eye_panel_meters + (view == 1 ? pixel_meters : 0.0f);
	const float distance_squared = x * x + y * y;
	const float uv_per_tangent = 0.5f / tanf(xdev->hmd->distortion.fov[view].angle_right);
	struct xrt_vec2 *channels[] = {&out->r, &out->g, &out->b};

	for (int channel = 0; channel < 3; ++channel) {
		const float radius = radius_meters[channel];
		const float r_squared = distance_squared / (radius * radius);
		float scale = coefficients[5];
		for (int power = 4; power >= 0; --power) {
			scale = coefficients[power] + r_squared * scale;
		}
		const float factor = uv_per_tangent * scale / (radius * scale_at_unit_radius);
		*channels[channel] = (struct xrt_vec2){0.5f + x * factor, 0.5f - y * factor};
	}

	return XRT_SUCCESS;
}

static xrt_result_t
cv10_get_view_poses(struct xrt_device *xdev,
                    const struct xrt_vec3 *default_eye_relation,
                    int64_t at_ns,
                    enum xrt_view_type view_type,
                    uint32_t view_count,
                    struct xrt_space_relation *out_head_relation,
                    struct xrt_fov *out_fovs,
                    struct xrt_pose *out_poses)
{
	struct xrt_vec3 eye_relation = *default_eye_relation;
	const int ipd_mm = android_globals_get_cv10_ipd_mm();
	if (ipd_mm > 0) {
		eye_relation.x = (float)ipd_mm / 1000.0f;
	}

	return u_device_get_view_poses(xdev, &eye_relation, at_ns, view_type, view_count, out_head_relation, out_fovs,
	                               out_poses);
}

struct xrt_device *
cv10_device_create(void)
{
	struct cv10_device *d = U_DEVICE_ALLOCATE(struct cv10_device, U_DEVICE_ALLOC_HMD | U_DEVICE_ALLOC_TRACKING_NONE, 2, 0);
	if (!d) return NULL;
	struct xrt_device *xdev = &d->base;
	xdev->name = XRT_DEVICE_GENERIC_HMD;
	xdev->device_type = XRT_DEVICE_TYPE_HMD;
	snprintf(xdev->str, sizeof(xdev->str), "Huawei VR Glass CV10 (USB IMU)");
	snprintf(xdev->serial, sizeof(xdev->serial), "Huawei-CV10-USB");
	u_device_populate_function_pointers(xdev, cv10_pose, cv10_destroy);
	xdev->get_view_poses = cv10_get_view_poses;
	xdev->get_visibility_mask = u_device_get_visibility_mask;
	xdev->inputs[0].name = XRT_INPUT_GENERIC_HEAD_POSE;
	xdev->inputs[1].name = XRT_INPUT_GENERIC_HEAD_DETECT;
	xdev->inputs[1].active = false;
	xdev->supported.presence = true;
	xdev->update_inputs = cv10_update_inputs;
	atomic_init(&d->wear_state, -1);
	xdev->supported.orientation_tracking = true;
	xdev->supported.position_tracking = false;
	// The simulated pose already has floor-relative height, so there is no nominal origin lift.
	u_tracking_origin_init(xdev->tracking_origin, XRT_TRACKING_TYPE_OTHER, "Huawei CV10 IMU");
	atomic_init(&d->eye_height, CV10_DEFAULT_EYE_HEIGHT_M);
	d->kit_fallback_position = (struct xrt_vec3){0, CV10_DEFAULT_EYE_HEIGHT_M, 0};
	d->kit_fallback_rotation = (struct xrt_quat){0, 0, 0, 1};
	d->kit_imu_alignment = (struct xrt_quat){0, 0, 0, 1};
	d->kit_imu_alignment_valid = false;
	// Prefer 6DoF whenever a complete locator kit is available (auto-started
	// by the capability probe), or when the user already started the service.
	// Otherwise stay on the USB-IMU 3DoF path. Cinema (fixed-view) mode keeps
	// the reference frame constant for the entire device lifetime.
	bool pure3dof = cv10_kit_query("pure3DofRequested", true);
	// Pure 3DoF disables only head translation from SLAM. Keep the normal
	// USB-IMU head model and eye-height calibration; cinema is a separate fixed-view mode.
	d->cinema = cv10_kit_mode("cinemaRequested");
	bool six_dof_capable = cv10_kit_six_dof_capable();
	bool tracking_requested = cv10_kit_mode("trackingRequested");
	// Select the locator path as soon as the USB kit is enumerated. The first
	// OpenXR system query can happen before Android grants USB permission and
	// before the foreground tracking service starts. Locking the device to 3DoF
	// at that moment prevents a later service start from ever supplying head SLAM.
	bool kit_connected = cv10_kit_connected();
	d->use_kit = !d->cinema && !pure3dof && (six_dof_capable || tracking_requested || kit_connected);
	U_LOG_E("CV10 tracking path: %s (sixDofCapable=%d, trackingRequested=%d, pure3DoF=%d)",
	        d->use_kit ? "6DoF locator kit" : "3DoF USB-IMU fallback",
	        six_dof_capable ? 1 : 0, tracking_requested ? 1 : 0, pure3dof ? 1 : 0);
	xdev->hmd->view_count = 2;
	// The stock CV10 runtime reports a symmetric 95-degree field of view for each eye.
	const struct u_device_simple_info optics = {
	    .display = {3200, 1600, 2.0f * cv10_eye_panel_meters, cv10_eye_panel_meters},
	    .lens_horizontal_separation_meters = cv10_eye_panel_meters,
	    .lens_vertical_position_meters = cv10_eye_panel_meters / 2.0f,
	    .fov = {DEG_TO_RAD(cv10_fov_degrees), DEG_TO_RAD(cv10_fov_degrees)},
	};
	if (!u_device_setup_split_side_by_side(xdev, &optics)) { u_device_free(xdev); return NULL; }
	xdev->hmd->views[0].rot = u_device_rotation_left;
	xdev->hmd->views[1].rot = u_device_rotation_right;
	xdev->hmd->screens[0].nominal_frame_interval_ns = 11111111;
	// The panel mode is negotiated by the phone (90 Hz on Fold7, 70 Hz on Beam Pro), so follow
	// the actual CV10 display instead of a fixed 90 Hz.
	const float refresh_rate =
	    android_custom_surface_get_cv10_refresh_rate(android_globals_get_vm(), android_globals_get_context());
	if (isfinite(refresh_rate) && refresh_rate > 0.0f) {
		xdev->hmd->screens[0].nominal_frame_interval_ns = time_s_to_ns(1.0f / refresh_rate);
	}
	xdev->compute_distortion = cv10_compute_distortion;
	xdev->hmd->distortion.models = XRT_DISTORTION_MODEL_COMPUTE;
	xdev->hmd->distortion.preferred = XRT_DISTORTION_MODEL_COMPUTE;
	u_distortion_mesh_fill_in_compute(xdev);
	if (os_thread_helper_init(&d->worker) != 0) { u_device_free(xdev); return NULL; }
	m_imu_3dof_init(&d->fusion, M_IMU_3DOF_USE_GRAVITY_DUR_20MS);
	m_relation_history_create(&d->history);
	if (!d->history || os_thread_helper_start(&d->worker, cv10_worker, d) != 0) {
		cv10_destroy(xdev);
		return NULL;
	}
	if (d->use_kit && os_thread_helper_init(&d->kit_worker) == 0) {
		m_relation_history_create(&d->kit_history);
		if (d->kit_history && os_thread_helper_start(&d->kit_worker, cv10_kit_worker, d) == 0) {
			xdev->supported.position_tracking = true;
			u_tracking_origin_init(xdev->tracking_origin, XRT_TRACKING_TYPE_EXTERNAL_SLAM, "Huawei CV10 locator");
		} else {
			os_thread_helper_destroy(&d->kit_worker);
			m_relation_history_destroy(&d->kit_history);
		}
	}
	return xdev;
}
