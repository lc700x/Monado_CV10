// SPDX-License-Identifier: GPL-3.0-or-later
#include "cv10_controller.h"
#include "cv10_cf20_pose_cache.h"
#include "cv10_cf20_pose_filter.h"
#include "cv10_pose_models.h"
#include "cv10_touchpad.h"
#include "cv10_device.h"

#include <math.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/system_properties.h>

#include "xrt/xrt_system.h"
#include "android/android_globals.h"
#include "math/m_api.h"
#include "math/m_relation_history.h"
#include "os/os_threading.h"
#include "os/os_time.h"
#include "util/u_debug.h"
#include "util/u_device.h"
#include "util/u_logging.h"
#include "util/u_time.h"

#define CV10_CONTROLLER_READER "org.freedesktop.monado.openxr_runtime.Cv10ControllerReader"
#define CV10_REPORT_TIMEOUT_NS (250 * U_TIME_1MS_IN_NS)
// 0..14: orientation, buttons, source, yaw, fixed position flag and XYZ, link/Home epochs.
// Phone samples: 0..3 calibrated ray, 8..11 physical grip, 14 center epoch, 15 touch, 16/17 XY, 18 pad click.
// 15..19: raw battery, button mask, trackpad X/Y, role mode; physical CF20 only.
// 20: mapped actions, 21: other-hand actions, 22: CF20 stick curve or phone secondary hand enabled.
// 23: CF20 pose-processing options.
// 32: per-source aim pitch in degrees.
#define CV10_AIM_PITCH_REPORT_INDEX 32
#define CV10_CONTROLLER_REPORT_FLOATS (CV10_AIM_PITCH_REPORT_INDEX + 1)
// 6DoF kit readHand() extension: 0..9 as before, 10 trigger, 11 grip, 12/13 stick,
// 14 stick click, 15 Home, 16 confirm, 17..19 optical ring position (Parallax layout).
#define CV10_KIT_REPORT_FLOATS 20
#define CV10_CF20_POSE_BATCH_CAPACITY 16 // Matches Cv10Cf20PoseQueue.CAPACITY.
#define CV10_CONTROLLER_PREDICTION_NS (20 * U_TIME_1MS_IN_NS)
#define CV10_CF20_CLOCK_ALLOWANCE_NS (12 * U_TIME_1MS_IN_NS)

enum cv10_controller_input
{
	CV10_SELECT,
	CV10_MENU,
	CV10_GRIP,
	CV10_AIM,
	CV10_MODEL,
	CV10_PAD_CLICK, CV10_PAD_TOUCH, CV10_PAD_XY,
	// Physical CF20 inputs only from here on.
	CV10_HOME, CV10_BACK, CV10_VOLUME_UP, CV10_VOLUME_DOWN, CV10_TRIGGER, CV10_TRIGGER_VALUE,
	CV10_INPUT_COUNT,
};

// 6DoF kit hands are still XRT_DEVICE_SIMPLE_CONTROLLER for the launcher's Simple profile, but
// their HID reports carry a trigger, grip sensor, thumbstick and four buttons. ALVR suggests the
// Oculus Touch profile, so expose those physical controls under the Touch input names; otherwise
// every trigger/stick/face-button binding is rejected and SteamVR only sees the two Simple clicks.
// These slots start right after CV10_MODEL, reusing the indices the CF20/phone layouts do not use
// on a kit device.
enum cv10_kit_input
{
	CV10_KIT_TRIGGER_VALUE = CV10_MODEL + 1,
	CV10_KIT_TRIGGER_TOUCH,
	CV10_KIT_SQUEEZE_VALUE,
	CV10_KIT_THUMBSTICK,
	CV10_KIT_THUMBSTICK_CLICK,
	CV10_KIT_THUMBSTICK_TOUCH,
	CV10_KIT_A_CLICK,
	CV10_KIT_A_TOUCH,
	CV10_KIT_B_CLICK,
	CV10_KIT_B_TOUCH,
	CV10_KIT_X_CLICK,
	CV10_KIT_X_TOUCH,
	CV10_KIT_Y_CLICK,
	CV10_KIT_Y_TOUCH,
	CV10_KIT_MENU_CLICK,
	CV10_KIT_SYSTEM_CLICK,
	CV10_KIT_THUMBREST_TOUCH,
	CV10_KIT_INPUT_COUNT,
};

// Kit HID button bits, see Cv10KitReport.Hand.
#define CV10_KIT_BUTTON_HOME 0x02u
#define CV10_KIT_BUTTON_STICK_CLICK 0x08u
#define CV10_KIT_BUTTON_BACK 0x10u
#define CV10_KIT_BUTTON_CONFIRM 0x20u
// Touch sensor bits from the same record (0x21), see Cv10KitReport.Hand.touches.
#define CV10_KIT_TOUCH_BACK 0x01u
#define CV10_KIT_TOUCH_STICK 0x04u
#define CV10_KIT_TOUCH_TRIGGER 0x10u
#define CV10_KIT_TOUCH_CONFIRM 0x40u
// CV10_KIT_TOUCH_TRIGGER (0x21 bit4) is the real trigger contact. Record 0x22 bit0 is a
// grip/contact state that the motion3/motion4 captures hold high for 34-44% of a session, so
// it must not be used as the trigger (that pinned ALVR's trigger on). It is still packed above
// the touch byte by readHand() for diagnostics only.
// Trigger and grip arrive normalized to 0..1 by Cv10KitTrackingService.kitAnalog(), which also
// removes the resting offsets measured in the calibration captures. The raw field is a small
// short (0..4) scaled by 25, so the usable span is 0..100; ALVR forwards the scalar straight to
// SteamVR, so a 0..1 value is needed.
// The stick rests slightly below the SDK's calibrated center (about -0.08 in the -1..1 range),
// and ALVR forwards the axes without filtering. A radial deadzone keeps that offset from
// drifting games while the rescale keeps the remaining travel linear up to full deflection.
#define CV10_KIT_STICK_DEADZONE 0.15f


enum cv10_phone_huawei_input
{
	// Phone-only aliases occupy the same device-local slots as the CF20 entries.
	CV10_PHONE_HUAWEI_PAD_TOUCH = CV10_HOME,
	CV10_PHONE_HUAWEI_PAD_XY,
	CV10_PHONE_HUAWEI_BACK,
	CV10_PHONE_HUAWEI_TRIGGER,
	CV10_PHONE_HUAWEI_TRIGGER_VALUE,
	CV10_PHONE_HUAWEI_PAD_CLICK,
	CV10_PHONE_ALVR_GRIP,
	CV10_PHONE_INPUT_COUNT,
};

// Touch grip and aim are routed to the existing native pose inputs by the binding resolver.
static const enum xrt_input_name touch_inputs[] = {
    XRT_INPUT_TOUCH_TRIGGER_TOUCH, XRT_INPUT_TOUCH_TRIGGER_VALUE,
    XRT_INPUT_TOUCH_MENU_CLICK, XRT_INPUT_TOUCH_SYSTEM_CLICK,
    XRT_INPUT_TOUCH_THUMBSTICK_CLICK, XRT_INPUT_TOUCH_THUMBSTICK_TOUCH, XRT_INPUT_TOUCH_THUMBSTICK,
    XRT_INPUT_TOUCH_A_CLICK, XRT_INPUT_TOUCH_A_TOUCH, XRT_INPUT_TOUCH_B_CLICK, XRT_INPUT_TOUCH_B_TOUCH,
    XRT_INPUT_TOUCH_X_CLICK, XRT_INPUT_TOUCH_X_TOUCH, XRT_INPUT_TOUCH_Y_CLICK, XRT_INPUT_TOUCH_Y_TOUCH,
    XRT_INPUT_TOUCH_SQUEEZE_VALUE,
};

enum cv10_action_bit
{
    CV10_ACTION_TRIGGER = 1u << 0, CV10_ACTION_MENU = 1u << 1, CV10_ACTION_STICK = 1u << 2,
    CV10_ACTION_A = 1u << 3, CV10_ACTION_B = 1u << 4, CV10_ACTION_X = 1u << 5,
    CV10_ACTION_Y = 1u << 6, CV10_ACTION_GRIP = 1u << 7, CV10_ACTION_HOME = 1u << 8,
};

enum cv10_touch_sample
{
    TOUCH_TRIGGER_CONTACT = CV10_PHONE_INPUT_COUNT, TOUCH_TRIGGER_VALUE,
    TOUCH_MENU, TOUCH_SYSTEM, TOUCH_STICK_CLICK, TOUCH_STICK_TOUCH, TOUCH_STICK,
    TOUCH_A, TOUCH_A_CONTACT, TOUCH_B, TOUCH_B_CONTACT, TOUCH_X, TOUCH_X_CONTACT, TOUCH_Y, TOUCH_Y_CONTACT,
    TOUCH_GRIP, CV10_TOTAL_INPUT_COUNT,
};

_Static_assert(ARRAY_SIZE(touch_inputs) == CV10_TOTAL_INPUT_COUNT - CV10_PHONE_INPUT_COUNT,
               "Touch profile input declarations and samples must match");

// Input names for the 6DoF kit layout, indexed from CV10_KIT_TRIGGER_VALUE. The kit hardware has
// one confirm/back pair per hand, so both A/B (right) and X/Y (left) Touch names are exposed with
// the same physical buttons; ALVR's Quest profile only binds the pair that matches the hand.
static const enum xrt_input_name kit_inputs[] = {
    XRT_INPUT_TOUCH_TRIGGER_VALUE,
    XRT_INPUT_TOUCH_TRIGGER_TOUCH,
    XRT_INPUT_TOUCH_SQUEEZE_VALUE,
    XRT_INPUT_TOUCH_THUMBSTICK,
    XRT_INPUT_TOUCH_THUMBSTICK_CLICK,
    XRT_INPUT_TOUCH_THUMBSTICK_TOUCH,
    XRT_INPUT_TOUCH_A_CLICK,
    XRT_INPUT_TOUCH_A_TOUCH,
    XRT_INPUT_TOUCH_B_CLICK,
    XRT_INPUT_TOUCH_B_TOUCH,
    XRT_INPUT_TOUCH_X_CLICK,
    XRT_INPUT_TOUCH_X_TOUCH,
    XRT_INPUT_TOUCH_Y_CLICK,
    XRT_INPUT_TOUCH_Y_TOUCH,
    XRT_INPUT_TOUCH_MENU_CLICK,
    XRT_INPUT_TOUCH_SYSTEM_CLICK,
    XRT_INPUT_TOUCH_THUMBREST_TOUCH,
};

_Static_assert(ARRAY_SIZE(kit_inputs) == CV10_KIT_INPUT_COUNT - (CV10_MODEL + 1),
               "Kit input declarations must match the enum layout");

struct cv10_controller
{
	struct xrt_device base;
	struct xrt_device *head;
	struct cv10_arm_model arm;
	struct cv10_cf20_pose_cache grip_cache;
	struct cv10_cf20_pose_filter cf20_pose;
	struct xrt_vec3 fixed_origin;
	uint16_t link_epoch;
	uint16_t home_epoch;
	struct os_thread_helper worker;
	struct m_relation_history *history;
	struct m_relation_history *phone_grip_history;
	int64_t report_ns;
	int64_t pose_ns;
	int64_t select_ns;
	int64_t menu_ns;
	bool select;
	bool menu;
	bool orientation_valid;
	bool kit_pointer;
	float kit_height_m;
	bool capture_heading;
	struct xrt_quat pointer_heading;
	int64_t ring_local_ns;
	struct xrt_vec3 ring_local;
	int64_t ring_ns;
	struct xrt_vec3 ring_position;
	bool ring_world_tracked;
	int64_t grip_display_ns, ring_return_ns;
	struct xrt_vec3 grip_display, ring_return_from;
	bool phone;
	bool phone_aims_from_top_edge;
	int battery_percent;
	struct xrt_input samples[CV10_TOTAL_INPUT_COUNT];
	int mode;
	struct xrt_quat previous_orientation;
	struct xrt_quat previous_body;
	struct xrt_vec3 kit_angvel_smooth;
	int64_t kit_last_orient_ns;
	int64_t perf_first_ns, perf_last_ns, perf_worst_gap_ns;
	int64_t perf_excess_prediction_ns;
	unsigned perf_samples, perf_queries, perf_clamped, perf_resampled;
	bool timing;
	struct xrt_system_roles roles;
	unsigned cf20_index, phone_index;
	int32_t kit_left_index, kit_right_index;
	bool has_cf20, has_phone;
	int32_t secondary_index;
	bool buttons_only, secondary_requested;
	xrt_result_t (*static_get_roles)(struct xrt_system_devices *, struct xrt_system_roles *);
	bool fixed_position;
	float cf20_yaw;
	float aim_pitch_degrees;
	bool kit;
	bool right;
	float kit_model_fix[3];
	float kit_aim_pitch;
	float kit_grip_pitch;
	float kit_lift;
	int64_t last_kit_pose_log_ns;
};

static bool
clear_exception(JNIEnv *env)
{
	if (!(*env)->ExceptionCheck(env)) {
		return false;
	}
	(*env)->ExceptionDescribe(env);
	(*env)->ExceptionClear(env);
	return true;
}

static bool
report_is_fresh(int64_t timestamp)
{
	int64_t now = os_monotonic_get_ns();
	return timestamp > 0 && timestamp <= now && now - timestamp <= CV10_REPORT_TIMEOUT_NS;
}

static void
clear_pose_history_locked(struct cv10_controller *d)
{
	m_relation_history_clear(d->history);
	if (d->phone_grip_history) m_relation_history_clear(d->phone_grip_history);
	d->pose_ns = 0;
	d->kit_last_orient_ns = 0;
	d->kit_angvel_smooth = (struct xrt_vec3){0, 0, 0};
	d->ring_local_ns = d->ring_ns = 0;
	d->grip_display_ns = d->ring_return_ns = 0;
	d->arm = (struct cv10_arm_model){0};
	d->cf20_pose = (struct cv10_cf20_pose_filter){0};
	cv10_cf20_pose_cache_clear(&d->grip_cache);
}

static void
update_pad(struct cv10_controller *d, bool pressed, bool touched, float x, float y, int64_t ns)
{
	cv10_update_touchpad(&d->samples[CV10_PAD_CLICK],
	                     &d->samples[CV10_PAD_TOUCH],
	                     &d->samples[CV10_PAD_XY],
	                     pressed, touched, (struct xrt_vec2){x, y}, ns);
}

static void
update_phone_inputs(struct cv10_controller *d, const float *values, int64_t ns)
{
	const bool select = values[5] != 0;
	update_pad(d, values[18] != 0, values[15] != 0, values[16], values[17], ns);
	d->samples[CV10_PHONE_HUAWEI_PAD_CLICK] = d->samples[CV10_PAD_CLICK];
	d->samples[CV10_PHONE_HUAWEI_PAD_TOUCH] = d->samples[CV10_PAD_TOUCH];
	d->samples[CV10_PHONE_HUAWEI_PAD_XY] = d->samples[CV10_PAD_XY];
	cv10_set_button(&d->samples[CV10_PHONE_HUAWEI_BACK], values[6] != 0, ns);
	cv10_set_button(&d->samples[CV10_PHONE_HUAWEI_TRIGGER], select, ns);
	struct xrt_input *value = &d->samples[CV10_PHONE_HUAWEI_TRIGGER_VALUE];
	value->value.vec1.x = select ? 1.0f : 0.0f;
	value->timestamp = d->samples[CV10_PHONE_HUAWEI_TRIGGER].timestamp;
	value->active = true;
}

static void
update_cf20_inputs(struct cv10_controller *d, const float *values, int64_t ns)
{
	unsigned buttons = (unsigned)values[16];
	bool trigger = (buttons & 0x01) != 0;
	cv10_set_button(&d->samples[CV10_TRIGGER], trigger, ns);
	cv10_set_button(&d->samples[CV10_VOLUME_DOWN], (buttons & 0x04) != 0, ns);
	cv10_set_button(&d->samples[CV10_VOLUME_UP], (buttons & 0x08) != 0, ns);
	cv10_set_button(&d->samples[CV10_HOME], (buttons & 0x10) != 0, ns);
	cv10_set_button(&d->samples[CV10_BACK], (buttons & 0x20) != 0, ns);
	struct xrt_input *value = &d->samples[CV10_TRIGGER_VALUE];
	value->value.vec1.x = trigger ? 1.0f : 0.0f;
	value->timestamp = d->samples[CV10_TRIGGER].timestamp;
	value->active = true;
	const bool touched = values[17] != 0 || values[18] != 0;
	update_pad(d, (buttons & 0x02) != 0, touched, values[17] / 127.5f - 1, 1 - values[18] / 127.5f, ns);
	d->battery_percent = (int)values[15];
	d->mode = (int)values[19];
}

static void
set_scalar_input(struct xrt_input *input, float value, int64_t ns)
{
	if (!input->active || input->value.vec1.x != value) input->timestamp = ns;
	input->active = true;
	input->value.vec1.x = value;
}

static void
update_touch_profile(struct cv10_controller *d, const float *values, int64_t ns)
{
	unsigned buttons = d->buttons_only ? (unsigned)values[21] : (unsigned)values[20];
	if (!d->phone) buttons |= (unsigned)values[21];
	bool xbox = values[23] != 0;
    bool right = !d->buttons_only && d->right;
    if (xbox) buttons |= (unsigned)values[right ? 31 : 30];
    float analog = xbox ? values[right ? 29 : 28] : 0;
    const bool trigger = (buttons & CV10_ACTION_TRIGGER) != 0 || analog > 0;
	struct xrt_input *samples = d->samples;
	cv10_set_button(&samples[TOUCH_TRIGGER_CONTACT], trigger, ns);
	set_scalar_input(&samples[TOUCH_TRIGGER_VALUE], (buttons & CV10_ACTION_TRIGGER) ? 1.0f : analog, ns);
    cv10_set_button(&samples[TOUCH_MENU], (buttons & (CV10_ACTION_MENU | CV10_ACTION_HOME)) != 0, ns);
	cv10_set_button(&samples[TOUCH_SYSTEM], (buttons & CV10_ACTION_HOME) != 0, ns);
	cv10_set_button(&samples[TOUCH_A], (buttons & CV10_ACTION_A) != 0, ns);
	cv10_set_button(&samples[TOUCH_B], (buttons & CV10_ACTION_B) != 0, ns);
	cv10_set_button(&samples[TOUCH_X], (buttons & CV10_ACTION_X) != 0, ns);
	cv10_set_button(&samples[TOUCH_Y], (buttons & CV10_ACTION_Y) != 0, ns);
	samples[TOUCH_A_CONTACT] = samples[TOUCH_A];
	samples[TOUCH_B_CONTACT] = samples[TOUCH_B];
	samples[TOUCH_X_CONTACT] = samples[TOUCH_X];
	samples[TOUCH_Y_CONTACT] = samples[TOUCH_Y];
	set_scalar_input(&samples[TOUCH_GRIP], (buttons & CV10_ACTION_GRIP) != 0, ns);
	struct xrt_vec2 axes = samples[CV10_PAD_XY].value.vec2;
	bool contact = !d->buttons_only && samples[CV10_PAD_TOUCH].value.boolean;
    if (xbox && !contact) {
        axes = (struct xrt_vec2){values[right ? 26 : 24], values[right ? 27 : 25]};
        contact = axes.x != 0 || axes.y != 0;
    }
	if (!d->phone && contact) {
		const float radius = hypotf(axes.x, axes.y);
		if (radius > 0.0f) {
			const float exponent = values[22] == 1.0f ? 1.65f : values[22] == 2.0f ? 0.65f : 1.0f;
			const float scale = powf(fminf(radius, 1.0f), exponent) / radius;
			axes.x *= scale;
			axes.y *= scale;
		}
	}
	cv10_update_touchpad(&samples[TOUCH_STICK_CLICK], &samples[TOUCH_STICK_TOUCH], &samples[TOUCH_STICK],
	                     (buttons & CV10_ACTION_STICK) != 0, contact, axes, ns);
}

static void
derive_velocity(const struct xrt_quat *previous, int64_t dt_ns, struct xrt_space_relation *relation)
{
	if (dt_ns < U_TIME_1MS_IN_NS || dt_ns > 100 * U_TIME_1MS_IN_NS) return;
	struct xrt_quat q = relation->pose.orientation;
	if (math_quat_dot(previous, &q) < 0.0f) q = (struct xrt_quat){-q.x, -q.y, -q.z, -q.w};
	math_quat_finite_difference(previous, &q, (float)dt_ns * 1e-9f, &relation->angular_velocity);
	relation->relation_flags |= XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT;
}

DEBUG_GET_ONCE_LOG_OPTION(cv10_hand_timing, "CV10_HAND_TIMING", U_LOGGING_INFO)

static void
record_pose_timing(struct cv10_controller *d, int64_t pose_ns)
{
	if (!d->timing) return;
	if (d->perf_last_ns > 0) {
		int64_t gap = pose_ns - d->perf_last_ns;
		if (gap > d->perf_worst_gap_ns) d->perf_worst_gap_ns = gap;
	}
	d->perf_last_ns = pose_ns;
	if (d->perf_first_ns == 0) d->perf_first_ns = pose_ns;
	if (pose_ns - d->perf_first_ns >= 2 * U_TIME_1S_IN_NS) {
		const double window_s = (pose_ns - d->perf_first_ns) * 1e-9;
		U_LOG_I("CV10 hand timing %s: %.1f samples/s, %.1f distinct queries/s, worst input gap %.1f ms, age %.1f ms",
		        d->base.str, d->perf_samples / window_s, d->perf_queries / window_s,
		        d->perf_worst_gap_ns * 1e-6, (os_monotonic_get_ns() - pose_ns) * 1e-6);
		if (d->perf_queries > 0) {
			U_LOG_I("CV10 hand prediction %s: %u/%u queries capped, mean capped shortfall %.1f ms",
			        d->base.str, d->perf_clamped, d->perf_queries,
			        d->perf_clamped == 0 ? 0.0 : d->perf_excess_prediction_ns * 1e-6 / d->perf_clamped);
		}
		if (!d->phone) {
			U_LOG_I("CV10 CF20 pose history: %.1f resampled poses/s (interpolation %s, Kalman %s, prediction %s, "
			        "buffer %s)",
			        d->perf_resampled / window_s,
			        (d->cf20_pose.options & CV10_CF20_INTERPOLATE) ? "on" : "off",
		        (d->cf20_pose.options & CV10_CF20_KALMAN) ? "on" : "off",
			        (d->cf20_pose.options & CV10_CF20_PREDICT) ? "on" : "off",
			        cv10_cf20_pose_buffer_active(d->cf20_pose.options) ? "on" : "off");
		}
		d->perf_first_ns = pose_ns;
		d->perf_samples = 0;
		d->perf_queries = 0;
		d->perf_clamped = 0;
		d->perf_excess_prediction_ns = 0;
		d->perf_resampled = 0;
		d->perf_worst_gap_ns = 0;
	}
	d->perf_samples++;
}

static void
push_cf20_pose_locked(struct cv10_controller *d, const float *quaternion, int64_t pose_ns, unsigned options)
{
	if (pose_ns <= d->pose_ns) return;
	struct xrt_space_relation relation = XRT_SPACE_RELATION_ZERO;
	relation.pose.orientation = (struct xrt_quat){quaternion[0], quaternion[1], quaternion[2], quaternion[3]};
	math_quat_normalize(&relation.pose.orientation);
	relation.relation_flags = XRT_SPACE_RELATION_ORIENTATION_VALID_BIT |
	                          XRT_SPACE_RELATION_ORIENTATION_TRACKED_BIT |
	                          XRT_SPACE_RELATION_POSITION_VALID_BIT;
	if (d->fixed_position) {
		relation.pose.position = d->fixed_origin;
		if (!d->right) relation.pose.position.x *= -1;
	}
	if (d->cf20_yaw != 0.0f) {
		const struct xrt_vec3 up = {0, 1, 0};
		struct xrt_quat alignment, aligned;
		math_quat_from_angle_vector(d->cf20_yaw, &up, &alignment);
		math_quat_rotate(&alignment, &relation.pose.orientation, &aligned);
		relation.pose.orientation = aligned;
	}
	if (pose_ns - d->pose_ns > CV10_CF20_POSE_RESET_GAP_NS || d->cf20_pose.options != options) {
		cv10_cf20_pose_cache_clear(&d->grip_cache);
	}
	record_pose_timing(d, pose_ns);
	unsigned added = cv10_cf20_pose_filter_push(&d->cf20_pose, d->history, &relation, pose_ns, options);
	if (d->timing) d->perf_resampled += added;
	d->pose_ns = pose_ns;
}

// Publish the 6DoF kit's Touch-profile controls into the sample slots. The Parallax Java
// tracker already applies the stick deadzone and publishes trigger/grip normalized to 0..1,
// stick in -1..1, and stick-click/Home/confirm as separate boolean slots (14/15/16).
static void
update_kit_inputs(struct cv10_controller *d, const float *values, int64_t ns)
{
	struct xrt_input *samples = d->samples;
	set_scalar_input(&samples[CV10_KIT_TRIGGER_VALUE], values[10], ns);
	cv10_set_button(&samples[CV10_KIT_TRIGGER_TOUCH], values[10] > 0, ns);
	set_scalar_input(&samples[CV10_KIT_SQUEEZE_VALUE], values[11], ns);
	struct xrt_input *stick = &samples[CV10_KIT_THUMBSTICK];
	if (!stick->active || stick->value.vec2.x != values[12] || stick->value.vec2.y != values[13]) {
		stick->timestamp = ns;
	}
	stick->value.vec2 = (struct xrt_vec2){values[12], values[13]};
	stick->active = true;
	const bool confirm = values[16] != 0;
	const bool back = values[6] != 0;
	const bool stick_click = values[14] != 0;
	cv10_set_button(&samples[CV10_KIT_THUMBSTICK_CLICK], stick_click, ns);
	cv10_set_button(&samples[CV10_KIT_THUMBSTICK_TOUCH],
	                stick_click || values[12] * values[12] + values[13] * values[13] > 0.0625f, ns);
	cv10_set_button(&samples[CV10_KIT_A_CLICK], confirm, ns);
	cv10_set_button(&samples[CV10_KIT_A_TOUCH], confirm, ns);
	cv10_set_button(&samples[CV10_KIT_B_CLICK], back, ns);
	cv10_set_button(&samples[CV10_KIT_B_TOUCH], back, ns);
	cv10_set_button(&samples[CV10_KIT_X_CLICK], confirm, ns);
	cv10_set_button(&samples[CV10_KIT_X_TOUCH], confirm, ns);
	cv10_set_button(&samples[CV10_KIT_Y_CLICK], back, ns);
	cv10_set_button(&samples[CV10_KIT_Y_TOUCH], back, ns);
	cv10_set_button(&samples[CV10_KIT_MENU_CLICK], back, ns);
	cv10_set_button(&samples[CV10_KIT_SYSTEM_CLICK], values[15] != 0, ns);
	cv10_set_button(&samples[CV10_KIT_THUMBREST_TOUCH], false, ns);
}


static void
update_report_with_poses(struct cv10_controller *d,
                         int64_t timestamp,
                         int64_t pose_ns,
                         const float *values,
                         const jlong *batch_times,
                         const float *batch_quaternions,
                         size_t batch_count)
{
	os_thread_helper_lock(&d->worker);
	if (!report_is_fresh(timestamp) || (d->buttons_only && values[22] == 0)) {
		if (d->report_ns > 0 && !d->kit) {
			clear_pose_history_locked(d);
			memset(d->samples, 0, sizeof(d->samples));
			d->perf_first_ns = d->perf_last_ns = d->perf_worst_gap_ns = 0;
			d->perf_samples = d->perf_queries = d->perf_clamped = d->perf_resampled = 0;
			d->perf_excess_prediction_ns = 0;
		}
		if (d->kit) {
			// A short HID/USB stall must not teleport the hand to the home pose.
			// Keep the last relation history; controller_pose holds it briefly.
			d->select = false;
			d->menu = false;
			d->secondary_requested = false;
		} else {
			d->report_ns = 0;
			d->orientation_valid = false;
			d->secondary_requested = false;
			d->select = false;
			d->menu = false;
		}
	} else {
		const bool phone = d->phone;
		// Touch and button events can arrive between two orientation callbacks.
		const int64_t input_ns = phone ? os_monotonic_get_ns() : timestamp;
		if (!d->kit) {
			if (phone && !d->buttons_only) {
				update_phone_inputs(d, values, input_ns);
				d->secondary_requested = values[22] != 0;
			} else if (!phone) {
				update_cf20_inputs(d, values, input_ns);
			}
			update_touch_profile(d, values, input_ns);
			d->aim_pitch_degrees = values[CV10_AIM_PITCH_REPORT_INDEX];
		} else {
			update_kit_inputs(d, values, input_ns);
		}
		const float yaw = (!d->kit && !phone) ? values[8] : 0.0f;
		const bool fixed_position = !d->kit && !phone && values[9] != 0;
		const uint16_t link_epoch = (!d->kit && !phone) ? (uint16_t)values[13] : 0;
		// Kit field 4: 0 unavailable, 1 tracked 6DoF, 2 IMU pointer, 3 held 6DoF position (untracked).
		const bool pointer = d->kit && values[4] == 2;
		// In pointer reports slot 8 carries the signed world-up correction, in metres.
		d->kit_height_m = pointer && isfinite(values[8]) && fabsf(values[8]) <= 0.20f ? values[8] : 0.0f;
		const uint16_t home_epoch = pointer ? (uint16_t)values[7] : !d->kit ? (uint16_t)values[14] : 0;
		const bool moved_origin = fixed_position &&
		    (d->fixed_origin.x != values[10] || d->fixed_origin.y != values[11] || d->fixed_origin.z != values[12]);
		const bool reset_pose = !d->kit &&
		    (d->cf20_yaw != yaw || d->fixed_position != fixed_position || moved_origin ||
		     d->link_epoch != link_epoch || d->home_epoch != home_epoch);
		// Kit pointer/optical mode flips must not clear the pose history: both
		// modes share one continuous IMU orientation, and clearing it produced
		// visible jumps whenever the optical state alternated.
		d->kit_pointer = pointer;
		if (d->kit && pointer && d->home_epoch != home_epoch) {
			// HOME long-press recenters the IMU pointer: HandPointer resets its
			// relative orientation and bumps its epoch. Recapture the world heading
			// from the current head gaze so the ray and model face forward now.
			if (d->pose_ns != 0) d->capture_heading = true;
			d->home_epoch = home_epoch;
		}
		if (reset_pose) {
			clear_pose_history_locked(d);
			d->report_ns = 0;
			d->fixed_position = fixed_position;
			d->cf20_yaw = yaw;
			d->link_epoch = link_epoch;
			d->home_epoch = home_epoch;
			if (fixed_position) {
				d->fixed_origin = (struct xrt_vec3){values[10], values[11], values[12]};
			}
		}
		const unsigned secondary = d->buttons_only ? (unsigned)values[21] : 0;
		const bool select = d->buttons_only ? (secondary & CV10_ACTION_TRIGGER) != 0 : values[5] != 0;
		const bool menu = d->buttons_only ? (secondary & CV10_ACTION_MENU) != 0 : values[6] != 0;
		if (d->report_ns == 0 || d->select != select) {
			d->select_ns = input_ns;
		}
		if (d->report_ns == 0 || d->menu != menu) {
			d->menu_ns = input_ns;
		}
		d->select = select;
		d->menu = menu;
		d->report_ns = timestamp;
		bool valid = !d->buttons_only && values[4] != 0 && report_is_fresh(pose_ns);
		if (valid && !phone && !d->kit) {
			const unsigned options =
			    (unsigned)values[23] &
			    (CV10_CF20_INTERPOLATE | CV10_CF20_KALMAN | CV10_CF20_PREDICT | CV10_CF20_BUFFER);
			// Older poses belong to the previous coordinate system when a recenter is observed.
			if (!reset_pose) {
				for (size_t i = 0; i < batch_count; ++i) {
					push_cf20_pose_locked(d, &batch_quaternions[4 * i], batch_times[i], options);
				}
			}
			push_cf20_pose_locked(d, values, pose_ns, options);
		} else if (valid && pose_ns > d->pose_ns) {
			struct xrt_space_relation relation = XRT_SPACE_RELATION_ZERO;
			relation.pose.orientation = (struct xrt_quat){values[0], values[1], values[2], values[3]};
			math_quat_normalize(&relation.pose.orientation);
			relation.relation_flags = XRT_SPACE_RELATION_ORIENTATION_VALID_BIT |
			                          XRT_SPACE_RELATION_ORIENTATION_TRACKED_BIT |
			                          XRT_SPACE_RELATION_POSITION_VALID_BIT;
			if (pointer) {
				if (d->pose_ns == 0) d->capture_heading = true;
				relation.relation_flags &= ~XRT_SPACE_RELATION_POSITION_VALID_BIT;
			} else if (d->kit) {
				// The Android SDK server already returns controller position in
				// the shared HMD/world tracking space; keep it unchanged.
				relation.pose.position = (struct xrt_vec3){values[7], values[8], values[9]};
				if (values[4] == 1.0f) {
					relation.relation_flags |= XRT_SPACE_RELATION_POSITION_TRACKED_BIT;
				}
				if (isfinite(values[17]) && isfinite(values[18]) && isfinite(values[19])) {
					float vx = values[17], vy = values[18], vz = values[19];
					float speed = sqrtf(vx * vx + vy * vy + vz * vz);
					if (speed > 2.0f) {
						float s = 2.0f / speed;
						vx *= s; vy *= s; vz *= s;
					}
					relation.linear_velocity = (struct xrt_vec3){vx, vy, vz};
					relation.relation_flags |= XRT_SPACE_RELATION_LINEAR_VELOCITY_VALID_BIT;
				}
			} else if (phone) {
				struct xrt_space_relation body = relation;
				body.pose.orientation = (struct xrt_quat){values[8], values[9], values[10], values[11]};
				math_quat_normalize(&body.pose.orientation);
				d->phone_aims_from_top_edge = values[12] != 0;
				if (d->pose_ns > 0) derive_velocity(&d->previous_body, pose_ns - d->pose_ns, &body);
				d->previous_body = body.pose.orientation;
				m_relation_history_push(d->phone_grip_history, &body, pose_ns);
			}
			record_pose_timing(d, pose_ns);
			if (phone && d->pose_ns > 0) {
				derive_velocity(&d->previous_orientation, pose_ns - d->pose_ns, &relation);
			} else if (d->kit) {
				// Derive smoothed angular velocity only when the orientation actually
				// changes (avoiding zero-velocity notches between 4 ms polls and
				// 100 Hz libctrl3dof updates), enabling smooth display-time prediction.
				float dot = fabsf(math_quat_dot(&d->previous_orientation, &relation.pose.orientation));
				if (d->kit_last_orient_ns > 0 && dot < 0.9999995f) {
					int64_t dt_ns = pose_ns - d->kit_last_orient_ns;
					if (dt_ns >= U_TIME_1MS_IN_NS && dt_ns <= 100 * U_TIME_1MS_IN_NS) {
						struct xrt_space_relation tmp = relation;
						derive_velocity(&d->previous_orientation, dt_ns, &tmp);
						if (tmp.relation_flags & XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT) {
							const float a = 0.5f;
							d->kit_angvel_smooth.x += a * (tmp.angular_velocity.x - d->kit_angvel_smooth.x);
							d->kit_angvel_smooth.y += a * (tmp.angular_velocity.y - d->kit_angvel_smooth.y);
							d->kit_angvel_smooth.z += a * (tmp.angular_velocity.z - d->kit_angvel_smooth.z);
						}
					} else {
						d->kit_angvel_smooth = (struct xrt_vec3){0, 0, 0};
					}
					d->kit_last_orient_ns = pose_ns;
				} else if (d->kit_last_orient_ns == 0) {
					d->kit_last_orient_ns = pose_ns;
				} else if (pose_ns - d->kit_last_orient_ns > 25 * U_TIME_1MS_IN_NS) {
					d->kit_angvel_smooth.x *= 0.5f;
					d->kit_angvel_smooth.y *= 0.5f;
					d->kit_angvel_smooth.z *= 0.5f;
				}
				relation.angular_velocity = d->kit_angvel_smooth;
				relation.relation_flags |= XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT;
			}
			d->previous_orientation = relation.pose.orientation;
			m_relation_history_push(d->history, &relation, pose_ns);
			d->pose_ns = pose_ns;
		} else if (!valid && d->orientation_valid) {
			clear_pose_history_locked(d);
		}
		d->orientation_valid = valid;
		// The out-of-process OpenXR state tracker never calls update_inputs() for
		// controllers (only the head presence input in oxr_session.c). Without this
		// the grip/aim input active flags stay at their creation-time false value:
		// ALVR sees "INPUT NOT IN CACHE", grip/aim actions stay inactive and SteamVR
		// draws grey controllers. Keep the input flags in sync on every HID report.
		bool pose_tracked = valid && report_is_fresh(d->pose_ns);
		bool report_fresh = report_is_fresh(d->report_ns);
		d->base.inputs[CV10_SELECT].active = report_fresh;
		d->base.inputs[CV10_SELECT].timestamp = d->select_ns;
		d->base.inputs[CV10_SELECT].value.boolean = report_fresh && d->select;
		d->base.inputs[CV10_MENU].active = report_fresh;
		d->base.inputs[CV10_MENU].timestamp = d->menu_ns;
		d->base.inputs[CV10_MENU].value.boolean = report_fresh && d->menu;
		d->base.inputs[CV10_GRIP].active = pose_tracked;
		d->base.inputs[CV10_GRIP].timestamp = d->pose_ns;
		d->base.inputs[CV10_AIM].active = pose_tracked;
		d->base.inputs[CV10_AIM].timestamp = d->pose_ns;
		d->base.inputs[CV10_MODEL].active = (d->kit || d->phone) ? pose_tracked
		                                                        : report_is_fresh(d->report_ns);
		d->base.inputs[CV10_MODEL].timestamp = d->pose_ns;
		if (d->phone) {
			d->base.inputs[CV10_PHONE_ALVR_GRIP].active = pose_tracked;
			d->base.inputs[CV10_PHONE_ALVR_GRIP].timestamp = d->pose_ns;
		}
		if (d->kit) {
			for (unsigned i = CV10_KIT_TRIGGER_VALUE; i < CV10_KIT_INPUT_COUNT; i++) {
				d->base.inputs[i].active = report_fresh && d->samples[i].active;
				d->base.inputs[i].timestamp = d->samples[i].timestamp;
				d->base.inputs[i].value = d->samples[i].value;
			}
		}
	}
	if (d->kit) {
		// Keep the kit pose actions active even before its first HID packet. The
		// pose callback supplies a stable fallback until controller IMU reports arrive.
		int64_t pose_timestamp = d->pose_ns > 0 ? d->pose_ns : os_monotonic_get_ns();
		d->base.inputs[CV10_GRIP].active = true;
		d->base.inputs[CV10_GRIP].timestamp = pose_timestamp;
		d->base.inputs[CV10_AIM].active = true;
		d->base.inputs[CV10_AIM].timestamp = pose_timestamp;
		d->base.inputs[CV10_MODEL].active = true;
		d->base.inputs[CV10_MODEL].timestamp = pose_timestamp;
	}
	os_thread_helper_unlock(&d->worker);
}

static void
update_report(struct cv10_controller *d, int64_t timestamp, int64_t pose_ns, const float *values)
{
	update_report_with_poses(d, timestamp, pose_ns, values, NULL, NULL, 0);
}

// The poller can outlive the HMD during teardown. Only copy the local observation here.
static void
kit_ring_sample(struct cv10_controller *d, int64_t sample_ns, const float *values)
{
	if (!report_is_fresh(sample_ns)) return;
	os_thread_helper_lock(&d->worker);
	if (d->kit_pointer && sample_ns > d->ring_local_ns) {
		d->ring_local = (struct xrt_vec3){values[17], values[18], values[19]};
		d->ring_local_ns = sample_ns;
	}
	os_thread_helper_unlock(&d->worker);
}

// Called under the controller lock during an active pose query. Resolve once at exposure time.
static bool
kit_reference_tracked(struct cv10_controller *d, const struct xrt_space_relation *head)
{
	// A measured grip in cinema mode only needs a tracked rotation about the fixed eye point.
	if (cv10_fixed_view(d->head))
		return (head->relation_flags & XRT_SPACE_RELATION_ORIENTATION_TRACKED_BIT) &&
		       (head->relation_flags & XRT_SPACE_RELATION_POSITION_VALID_BIT);
	return (head->relation_flags & XRT_SPACE_RELATION_POSITION_TRACKED_BIT) != 0;
}

static void
resolve_ring_locked(struct cv10_controller *d)
{
	int64_t ns = d->ring_local_ns;
	if (ns <= d->ring_ns || !report_is_fresh(ns)) return;
	struct xrt_space_relation head = XRT_SPACE_RELATION_ZERO;
	if (xrt_device_get_tracked_pose(d->head, XRT_INPUT_GENERIC_HEAD_POSE, ns, &head) != XRT_SUCCESS ||
	    !(head.relation_flags & XRT_SPACE_RELATION_ORIENTATION_VALID_BIT) ||
	    !(head.relation_flags & XRT_SPACE_RELATION_POSITION_VALID_BIT)) return;
	math_quat_rotate_vec3(&head.pose.orientation, &d->ring_local, &d->ring_position);
	math_vec3_accum(&head.pose.position, &d->ring_position);
	d->ring_world_tracked = kit_reference_tracked(d, &head);
	d->ring_ns = ns;
}


static void
kit_controller_reports(struct cv10_controller *d, JNIEnv *env, jobject context)
{
	jclass cls = cv10_load_java_class(env, context, CV10_KIT_TRACKING_SERVICE);
	if (clear_exception(env) || !cls) return;
	jmethodID read = (*env)->GetStaticMethodID(env, cls, "readHand", "(Z[F[J)J");
	if (!read) return;
	// 0..9: quat, tracked/type flag, Simple select/menu, position or epoch/height.
	// 10..16: trigger, grip, stick X/Y, stick click, Home, confirm. 17..19: optical ring.
	jfloatArray buffer = (*env)->NewFloatArray(env, CV10_KIT_REPORT_FLOATS);
	if (!buffer) return;
	jlongArray pose_time = (*env)->NewLongArray(env, 2);
	int64_t last_ring = 0;
	if (!pose_time) return;
	while (os_thread_helper_is_running(&d->worker)) {
		int64_t java_timestamp = (*env)->CallStaticLongMethod(env, cls, read, (jboolean)d->right, buffer, pose_time);
		if (clear_exception(env)) break;
		// Java System.nanoTime() and native clock_gettime(CLOCK_MONOTONIC) can use
		// different clocks on some Android builds (offset or RAW vs MONOTONIC). A
		// freshly returned JNI call is live by definition: stamp it with the native
		// monotonic clock so report_is_fresh() never rejects it. Same for the pose
		// timestamp when the Java value is not a native-fresh monotonic time.
		int64_t timestamp = java_timestamp > 0 ? os_monotonic_get_ns() : 0;
		if (timestamp > 0) {
			float values[CV10_KIT_REPORT_FLOATS];
			jlong times[2];
			(*env)->GetFloatArrayRegion(env, buffer, 0, CV10_KIT_REPORT_FLOATS, values);
			if (clear_exception(env)) break;
			(*env)->GetLongArrayRegion(env, pose_time, 0, 2, times);
			if (clear_exception(env)) break;
			int64_t native_pose_ns = report_is_fresh((int64_t)times[0]) ? (int64_t)times[0] : timestamp;
			update_report(d, timestamp, native_pose_ns, values);
			if (times[1] > last_ring) {
				kit_ring_sample(d, times[1], values);
				last_ring = times[1];
			}
		} else {
			update_report(d, 0, 0, NULL);
		}
		os_nanosleep(4 * U_TIME_1MS_IN_NS);
	}
	update_report(d, 0, 0, NULL);
}

static void *
controller_worker(void *ptr)
{
	struct cv10_controller *d = ptr;
	JavaVM *vm = (JavaVM *)android_globals_get_vm();
	jobject context = android_globals_get_context();
	JNIEnv *env = NULL;
	if (vm == NULL || context == NULL || (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) {
		return NULL;
	}
	if (d->phone) {
		jclass phone = cv10_load_java_class(env, context, "org.freedesktop.monado.openxr_runtime.Cv10PhoneControllerService");
		if (!phone || clear_exception(env)) goto done;
		jmethodID read = (*env)->GetStaticMethodID(env, phone, "read", "([F)J");
		if (!read) goto done;
		jfloatArray buffer = (*env)->NewFloatArray(env, CV10_CONTROLLER_REPORT_FLOATS);
		if (!buffer) goto done;
		int64_t previous = 0;
		while (os_thread_helper_is_running(&d->worker)) {
			int64_t ns = (*env)->CallStaticLongMethod(env, phone, read, buffer);
			if (clear_exception(env)) break;
			if (!report_is_fresh(ns)) ns = 0;
			if (ns != 0 || previous != 0) {
				float values[CV10_CONTROLLER_REPORT_FLOATS];
				(*env)->GetFloatArrayRegion(env, buffer, 0, CV10_CONTROLLER_REPORT_FLOATS, values);
				if (clear_exception(env)) break;
				update_report(d, ns, ns, values);
				if (d->buttons_only && values[22] == 0) ns = 0;
			}
			previous = ns;
			os_nanosleep((ns > 0 ? 4 : 20) * U_TIME_1MS_IN_NS);
		}
		update_report(d, 0, 0, NULL);
		goto done;
	}
	if (d->kit) {
		kit_controller_reports(d, env, context);
		goto done;
	}

	jclass cls = cv10_load_java_class(env, context, CV10_CONTROLLER_READER);
	if (cls == NULL) {
		goto done;
	}
	jmethodID open = (*env)->GetStaticMethodID(env, cls, "open",
	                                         "(Landroid/content/Context;)Lorg/freedesktop/monado/"
	                                         "openxr_runtime/Cv10ControllerReader;");
	if (open == NULL) {
		goto done;
	}
	jmethodID read = (*env)->GetMethodID(env, cls, "read", "([F[J[F)J");
	if (read == NULL) {
		goto done;
	}
	jmethodID current_address = (*env)->GetMethodID(env, cls, "isCurrent", "()Z");
	if (!current_address) goto done;
	jmethodID close = (*env)->GetMethodID(env, cls, "close", "()V");
	if (close == NULL) {
		goto done;
	}
	jfloatArray buffer = (*env)->NewFloatArray(env, CV10_CONTROLLER_REPORT_FLOATS);
	jlongArray batch_times = (*env)->NewLongArray(env, 2 + CV10_CF20_POSE_BATCH_CAPACITY);
	jfloatArray batch_quats = (*env)->NewFloatArray(env, 4 * CV10_CF20_POSE_BATCH_CAPACITY);
	if (buffer == NULL || batch_times == NULL || batch_quats == NULL) {
		goto done;
	}
	jobject reader = (*env)->CallStaticObjectMethod(env, cls, open, context);
	if (clear_exception(env) || reader == NULL) {
		goto done;
	}
	int64_t previous = 0, next_address_check = 0;
	while (os_thread_helper_is_running(&d->worker)) {
		int64_t now = os_monotonic_get_ns();
		if (now >= next_address_check) {
			next_address_check = now + U_TIME_1S_IN_NS;
			bool same = (*env)->CallBooleanMethod(env, reader, current_address);
			if (clear_exception(env)) break;
			if (!same) {
				(*env)->CallVoidMethod(env, reader, close);
				(*env)->DeleteLocalRef(env, reader);
				if (clear_exception(env)) goto done;
				update_report(d, 0, 0, NULL);
				reader = (*env)->CallStaticObjectMethod(env, cls, open, context);
				if (clear_exception(env) || !reader) goto done;
			}
		}
		int64_t timestamp = (*env)->CallLongMethod(env, reader, read, buffer, batch_times, batch_quats);
		if (clear_exception(env)) {
			break;
		}
		int64_t current = report_is_fresh(timestamp) ? timestamp : 0;
		if (current != 0) {
			// Calibration and Home epochs can change between two BLE notifications.
			float values[CV10_CONTROLLER_REPORT_FLOATS];
			jlong header[2]; // Count and newest pose time.
			(*env)->GetFloatArrayRegion(env, buffer, 0, CV10_CONTROLLER_REPORT_FLOATS, values);
			(*env)->GetLongArrayRegion(env, batch_times, 0, 2, header);
			if (clear_exception(env) || header[0] < 0 || header[0] > CV10_CF20_POSE_BATCH_CAPACITY) {
				break;
			}
			const jsize count = (jsize)header[0];
			jlong times[CV10_CF20_POSE_BATCH_CAPACITY];
			float quats[4 * CV10_CF20_POSE_BATCH_CAPACITY];
			if (count > 0) {
				(*env)->GetLongArrayRegion(env, batch_times, 2, count, times);
				(*env)->GetFloatArrayRegion(env, batch_quats, 0, 4 * count, quats);
				if (clear_exception(env)) break;
			}
			update_report_with_poses(d, current, header[1], values, times, quats, count);
		} else if (previous != 0) {
			update_report(d, 0, 0, NULL);
		}
		previous = current;
		os_nanosleep((current > 0 ? 4 : 20) * U_TIME_1MS_IN_NS);
	}
	update_report(d, 0, 0, NULL);
	(*env)->CallVoidMethod(env, reader, close);

done:
	clear_exception(env);
	(*vm)->DetachCurrentThread(vm);
	return NULL;
}

// Runtime calibration for the kit render model, read once per device creation:
// adb shell setprop debug.cv10.kitfix.z 15 then restart the runtime.
static float
kit_model_fix_degrees(const char *name, float fallback)
{
	char value[PROP_VALUE_MAX] = {0};
	__system_property_get(name, value);
	return value[0] != '\0' ? strtof(value, NULL) : fallback;
}

static xrt_result_t
controller_update_inputs(struct xrt_device *xdev)
{
	struct cv10_controller *d = (struct cv10_controller *)xdev;
	os_thread_helper_lock(&d->worker);
	bool fresh = report_is_fresh(d->report_ns);
	xdev->inputs[CV10_SELECT].active = fresh;
	xdev->inputs[CV10_SELECT].timestamp = d->select_ns;
	xdev->inputs[CV10_SELECT].value.boolean = fresh && d->select;
	xdev->inputs[CV10_MENU].active = fresh;
	xdev->inputs[CV10_MENU].timestamp = d->menu_ns;
	xdev->inputs[CV10_MENU].value.boolean = fresh && d->menu;
	// When a kit hand goes offline, keep the slot alive with the fixed home pose below. The kit
	// controller is created without a head device, so the fallback must key off d->kit alone:
	// gating on d->head left the pose invalid and hid the controller until the hand IMU warmed up.
	bool fallback = d->kit;
	bool tracked = (fresh && d->orientation_valid && report_is_fresh(d->pose_ns)) || fallback;
	xdev->inputs[CV10_GRIP].active = tracked;
	xdev->inputs[CV10_GRIP].timestamp = d->pose_ns;
	xdev->inputs[CV10_AIM].active = tracked;
	xdev->inputs[CV10_AIM].timestamp = d->pose_ns;
	xdev->inputs[CV10_MODEL].active = (d->kit || d->phone) ? tracked : fresh;
	xdev->inputs[CV10_MODEL].timestamp = d->pose_ns;
	{
		const unsigned end = xdev->input_count;
		for (unsigned i = CV10_PAD_CLICK; i < end; ++i) {
			const struct xrt_input *value = &d->samples[i];
			xdev->inputs[i].active = fresh && value->active;
			xdev->inputs[i].timestamp = value->timestamp;
			xdev->inputs[i].value = value->value;
		}
	}
	if (d->phone) {
		xdev->inputs[CV10_PHONE_ALVR_GRIP].active = tracked;
		xdev->inputs[CV10_PHONE_ALVR_GRIP].timestamp = d->pose_ns;
	}
	os_thread_helper_unlock(&d->worker);
	return XRT_SUCCESS;
}

static void
kit_apply_component(const struct xrt_pose *device, bool right, float x, float y, float z, float pitch,
                    struct xrt_pose *out);

// Keep IMU aiming independent of optical acquisition and loss.
static void
place_kit_pointer(struct cv10_controller *d, int64_t at_ns, struct xrt_space_relation *out)
{
	struct xrt_space_relation head = XRT_SPACE_RELATION_ZERO;
	if (xrt_device_get_tracked_pose(d->head, XRT_INPUT_GENERIC_HEAD_POSE, at_ns, &head) != XRT_SUCCESS ||
	    !(head.relation_flags & XRT_SPACE_RELATION_ORIENTATION_VALID_BIT)) {
		out->relation_flags = 0;
		return;
	}
	const struct xrt_vec3 up = {0, 1, 0}, forward = {0, 0, -1};
	struct xrt_vec3 gaze;
	math_quat_rotate_vec3(&head.pose.orientation, &forward, &gaze);
	if (d->capture_heading) {
		math_quat_from_angle_vector(atan2f(-gaze.x, -gaze.z), &up, &d->pointer_heading);
		d->capture_heading = false;
	}
	struct xrt_quat relative = out->pose.orientation;
	math_quat_rotate(&d->pointer_heading, &relative, &out->pose.orientation);
	// In 3DoF IMU pointer mode use the same orientation-only torso/arm model as
	// the phone and CF20 controllers, so every controller type shares one wrist
	// placement algorithm. The model anchors the wrist to the head position, so
	// keep the fixed shoulder estimate only as a fallback when the head pose has
	// no valid position (the arm model would otherwise clear the position flag).
	if ((head.relation_flags & XRT_SPACE_RELATION_POSITION_VALID_BIT) != 0) {
		struct xrt_space_relation arm_hand = *out;
		cv10_arm_model_apply(&d->arm, at_ns, &head, d->right, &arm_hand);
		out->pose.position = arm_hand.pose.position;
	} else {
		// Match the CF20 arm model's neutral wrist height: 0.75 m below the eye line.
		const struct xrt_vec3 shoulder = {d->right ? 0.19f : -0.19f, -0.75f, -0.21f};
		const struct xrt_vec3 reach = {0, 0, -0.24f};
		struct xrt_vec3 wrist, arm;
		math_quat_rotate_vec3(&d->pointer_heading, &shoulder, &wrist);
		math_quat_rotate_vec3(&out->pose.orientation, &reach, &arm);
		out->pose.position = head.pose.position;
		math_vec3_accum(&wrist, &out->pose.position);
		math_vec3_accum(&arm, &out->pose.position);
	}
	const struct xrt_vec3 wrist_pos = out->pose.position;
	out->relation_flags = XRT_SPACE_RELATION_ORIENTATION_VALID_BIT |
	                      XRT_SPACE_RELATION_ORIENTATION_TRACKED_BIT |
	                      (head.relation_flags & XRT_SPACE_RELATION_POSITION_VALID_BIT);
	int64_t previous_ring_ns = d->ring_ns;
	resolve_ring_locked(d);
	if (d->ring_ns != previous_ring_ns && d->ring_ns) {
		// Runtime baseline: the optical fit reports the LED-ring origin, while the
		// wrist estimate below is already in the grip frame. Convert the ring
		// target with the official openxr_grip component so the blend does not
		// swing between two frames (visible as height offset plus flicker).
		struct xrt_pose ring_pose = {.position = d->ring_position, .orientation = out->pose.orientation};
		struct xrt_pose grip_pose;
		kit_apply_component(&ring_pose, d->right, 0.007f, -0.00182941f, 0.1019482f, 0.3595380f,
		                    &grip_pose);
		d->ring_position = grip_pose.position;
	}
	// Tracking expires at 130 ms. Hold the last grip for 50 ms more before easing to the wrist.
	const int64_t now = os_monotonic_get_ns();
	const int64_t age = now - d->ring_ns;
	if (d->ring_ns != previous_ring_ns && now - previous_ring_ns > 180 * U_TIME_1MS_IN_NS &&
	    d->grip_display_ns && now - d->grip_display_ns < 100 * U_TIME_1MS_IN_NS) {
		d->ring_return_ns = now;
		d->ring_return_from = d->grip_display;
	}
	if (d->ring_ns && age >= 0 && age < 360 * U_TIME_1MS_IN_NS) {
		// Snap to the ring target inside the window; the grip-display smoothing
		// and ring-return ease below handle transitions. Age-scaled partial
		// blending oscillated with the irregular optical cadence (flicker).
		const float blend = 1.0f;
		struct xrt_vec3 *pos = &out->pose.position;
		pos->x += blend * (d->ring_position.x - pos->x);
		pos->y += blend * (d->ring_position.y - pos->y);
		pos->z += blend * (d->ring_position.z - pos->z);
		if (age <= 130 * U_TIME_1MS_IN_NS && d->ring_world_tracked && kit_reference_tracked(d, &head))
			out->relation_flags |= XRT_SPACE_RELATION_POSITION_TRACKED_BIT;
	} else if (d->ring_ns && d->grip_display_ns && age >= 360 * U_TIME_1MS_IN_NS) {
		// Optical gap: hold the last fused grip instead of swinging to the
		// wrist estimate (the two targets disagree by tens of cm, which read
		// as flicker). Velocity extrapolation amplified fit noise into jumps,
		// so gaps freeze position briefly and fade only after a long loss.
		struct xrt_vec3 *pos = &out->pose.position;
		if (age < 2000 * U_TIME_1MS_IN_NS) {
			*pos = d->grip_display;
		} else {
			float t = fminf(1.0f, ((float)age * 1e-6f - 2000.0f) / 600.0f);
			float blend = t * t * (3.0f - 2.0f * t);
			pos->x = d->grip_display.x + blend * (wrist_pos.x - d->grip_display.x);
			pos->y = d->grip_display.y + blend * (wrist_pos.y - d->grip_display.y);
			pos->z = d->grip_display.z + blend * (wrist_pos.z - d->grip_display.z);
		}
	}
	// A grip that had faded to the estimated wrist must also ease back on reacquisition.
	// Use wall time, not poll count: aim and grip may be queried in either order.
	if (d->ring_return_ns && now - d->ring_return_ns < 180 * U_TIME_1MS_IN_NS) {
		float t = (now - d->ring_return_ns) / (180.0f * U_TIME_1MS_IN_NS);
		float remain = 1.0f - t * t * (3.0f - 2.0f * t);
		struct xrt_vec3 *p = &out->pose.position;
		p->x += remain * (d->ring_return_from.x - p->x);
		p->y += remain * (d->ring_return_from.y - p->y);
		p->z += remain * (d->ring_return_from.z - p->z);
	} else if (d->ring_return_ns) {
		d->ring_return_ns = 0;
	} else if (d->ring_ns && age >= 0 && age < 130 * U_TIME_1MS_IN_NS &&
	           d->grip_display_ns && now - d->grip_display_ns < 60 * U_TIME_1MS_IN_NS) {
		// Suppress short world-space jumps when a head turn moves the
		// camera-relative ring fit. Follow deliberate reach without a slow tail.
		struct xrt_vec3 *p = &out->pose.position;
		float x = p->x - d->grip_display.x;
		float y = p->y - d->grip_display.y;
		float z = p->z - d->grip_display.z;
		float motion = fminf(1.0f, (x*x + y*y + z*z) / (0.018f * 0.018f));
		float tau = 0.040f - 0.035f * motion;
		float remaining = expf(-(now - d->grip_display_ns) * 1e-9f / tau);
		p->x -= remaining * x;
		p->y -= remaining * y;
		p->z -= remaining * z;
	}
	d->grip_display = out->pose.position;
	d->grip_display_ns = now;
	// Apply once, after optical/estimated blending and before deriving the aim origin.
	// A controller-local or camera-local offset would change direction with pitch.
	out->pose.position.y += d->kit_height_m;
}


static void
get_hand_pose_locked(struct cv10_controller *d, int64_t at_ns, struct cv10_hand_pose *pose)
{
	struct xrt_space_relation *out = &pose->grip;
	const int64_t now_ns = os_monotonic_get_ns();
	if (!d->kit && cv10_cf20_pose_cache_get(&d->grip_cache, at_ns, now_ns, CV10_REPORT_TIMEOUT_NS, pose)) {
		return;
	}

	// Polling may be faster than the IMU/BLE. Use the last velocity for a bounded prediction
	// so a fresh locate call advances between source reports without extrapolating a stale hand.
	const bool cf20 = !d->phone && !d->kit;
	const bool predict = !cf20 || (d->cf20_pose.options & CV10_CF20_PREDICT) != 0;
	// Enable bounded 16 ms display-time prediction for the 6DoF kit as well so
	// controllers advance to predictedDisplayTime alongside the HMD instead of lagging.
	const int64_t pred_cap_ns = d->kit ? (16 * U_TIME_1MS_IN_NS) : CV10_CONTROLLER_PREDICTION_NS;
	int64_t latest = d->pose_ns + (predict ? pred_cap_ns : 0);
	if (cf20 && predict) {
		// The reconstructed orientation can precede BLE delivery. Keep the original limit
		// relative to delivery, and bound extra extrapolation to about one CV10 frame.
		const int64_t delay_ns = d->report_ns - d->pose_ns;
		if (delay_ns > 0) {
			latest += delay_ns < CV10_CF20_CLOCK_ALLOWANCE_NS ? delay_ns : CV10_CF20_CLOCK_ALLOWANCE_NS;
		}
	}
	const int64_t query =
	    cf20 ? cv10_cf20_pose_query_time(d->cf20_pose.options, at_ns, latest) : (at_ns > latest ? latest : at_ns);
	if (d->timing) {
		d->perf_queries++;
		if (predict && at_ns > query) {
			d->perf_clamped++;
			d->perf_excess_prediction_ns += at_ns - query;
		}
	}
	const bool found = cf20 ? cv10_cf20_pose_filter_get(&d->cf20_pose, d->history, query, out)
	                       : m_relation_history_get(d->history, query, out) != M_RELATION_HISTORY_RESULT_INVALID;
	if (!found) {
		out->pose.orientation.w = 1;
		return;
	}
	if (d->kit_pointer) place_kit_pointer(d, at_ns, out);
	pose->aim_orientation = out->pose.orientation;
	pose->aim_angular_velocity = out->angular_velocity;
	pose->aim_velocity_valid = (out->relation_flags & XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT) != 0;
	if (d->phone) {
		struct xrt_space_relation body;
		if (m_relation_history_get(d->phone_grip_history, query, &body) == M_RELATION_HISTORY_RESULT_INVALID) {
			out->relation_flags = 0;
			return;
		}
		out->pose.orientation = body.pose.orientation;
		out->angular_velocity = body.angular_velocity;
		out->relation_flags &= ~XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT;
		out->relation_flags |= body.relation_flags & XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT;
	}
	if (!d->kit && !d->fixed_position) {
		struct xrt_space_relation head = XRT_SPACE_RELATION_ZERO;
		if (xrt_device_get_tracked_pose(d->head, XRT_INPUT_GENERIC_HEAD_POSE, at_ns, &head) != XRT_SUCCESS) {
			head = (struct xrt_space_relation)XRT_SPACE_RELATION_ZERO;
		}
		if (d->phone) {
			cv10_phone_arm_apply(&d->arm, query, &head, d->right, d->phone_aims_from_top_edge, out);
		} else {
			cv10_arm_model_apply(&d->arm, predict ? query : at_ns, &head, d->right, out);
		}
	}
	if (!d->kit) {
		// Pin the estimated wrist and both orientations for all spaces at this display time.
		cv10_cf20_pose_cache_put(&d->grip_cache, at_ns, now_ns, pose);
	}
}

// The kit's tracked pose is the LED-ring (render-model) origin. The PC driver's render
// model (huawei_controller_right.json) defines the OpenXR grip and aim as component-local
// transforms of that origin: the grip sits ~10 cm back along the handle and pitched 20.6
// degrees, the aim sits at the front tip pitched -39.4 degrees. Publishing the tracked
// origin directly left the hand ~10 cm in front of the handle, so compose the OEM offsets
// here. Model space keeps the tracked origin because the imported GLB is authored in the
// render-model frame.
static void
kit_apply_component(const struct xrt_pose *device, bool right, float x, float y, float z, float pitch,
                    struct xrt_pose *out)
{
	const struct xrt_vec3 local_x = {1, 0, 0};
	struct xrt_quat pitch_q;
	math_quat_from_angle_vector(pitch, &local_x, &pitch_q);
	const struct xrt_vec3 offset = {
	    .x = right ? -x : x,
	    .y = y,
	    .z = z,
	};
	struct xrt_vec3 rotated;
	math_quat_rotate_vec3(&device->orientation, &offset, &rotated);
	out->position.x = device->position.x + rotated.x;
	out->position.y = device->position.y + rotated.y;
	out->position.z = device->position.z + rotated.z;
	math_quat_rotate(&device->orientation, &pitch_q, &out->orientation);
}

static xrt_result_t
controller_pose(struct xrt_device *xdev, enum xrt_input_name name, int64_t at_ns, struct xrt_space_relation *out)
{
	struct cv10_controller *d = (struct cv10_controller *)xdev;
	*out = (struct xrt_space_relation)XRT_SPACE_RELATION_ZERO;
	out->pose.orientation.w = 1;
	const bool model = name == xdev->inputs[CV10_MODEL].name;
	const bool alvr_grip = d->phone && name == XRT_INPUT_CV10_PHONE_ALVR_GRIP_POSE;
	if (!model && !alvr_grip && name != XRT_INPUT_SIMPLE_GRIP_POSE && name != XRT_INPUT_SIMPLE_AIM_POSE) {
		return XRT_ERROR_INPUT_UNSUPPORTED;
	}
	os_thread_helper_lock(&d->worker);
	if (report_is_fresh(d->report_ns) && d->orientation_valid && report_is_fresh(d->pose_ns)) {
		struct cv10_hand_pose pose = {.grip = *out, .aim_orientation = {0, 0, 0, 1}};
		get_hand_pose_locked(d, at_ns, &pose);
		if (d->kit) {
			if (model) {
				// 3D Home render model only, tunable per axis with
				// debug.cv10.kitfix.x/y/z.
				static const struct xrt_vec3 axes[3] = {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}};
				for (int axis = 0; axis < 3; axis++) {
					if (d->kit_model_fix[axis] == 0.0f) continue;
					struct xrt_quat extra;
					math_quat_from_angle_vector(d->kit_model_fix[axis] * (float)M_PI / 180.0f,
					                            &axes[axis], &extra);
					math_quat_rotate(&pose.grip.pose.orientation, &extra, &pose.grip.pose.orientation);
				}
			}
			// The ray keeps the official fused orientation (same base as the model)
			// and only the official per-hand aim component offsets below.
		}
		*out = pose.grip;
		if (!model && !alvr_grip && d->kit && !d->kit_pointer && name == XRT_INPUT_SIMPLE_GRIP_POSE) {
			// Align OpenXR grip pose with the 3D Home controller direction and the
			// -39.4 deg aim axis: standard OpenXR apps (e.g. Wolvic Oculus Touch
			// model) author their controller handle in grip space pointing forward
			// along -Z, whereas the kit LED-ring device frame has the handle
			// pitched up relative to the aim axis.
			const struct xrt_pose device = out->pose;
			kit_apply_component(&device, d->right, 0.007f, -0.015f, 0.045f, d->kit_grip_pitch,
			                    &out->pose);
		}
		if (alvr_grip) {
			// Invert the Quest 2 render model's SteamVR tip pitch, measured as -37.4 degrees.
			const struct xrt_vec3 x = {1, 0, 0};
			struct xrt_quat correction;
			math_quat_from_angle_vector(0.65275314f, &x, &correction);
			math_quat_rotate(&pose.aim_orientation, &correction, &out->pose.orientation);
		}
		if (d->phone && (alvr_grip || name == XRT_INPUT_SIMPLE_AIM_POSE)) {
			out->angular_velocity = pose.aim_angular_velocity;
			out->relation_flags &= ~XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT;
			if (pose.aim_velocity_valid) out->relation_flags |= XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT;
		}
		if (name == XRT_INPUT_SIMPLE_AIM_POSE) {
			if (d->kit) {
				const struct xrt_pose device = pose.grip.pose;
				if (d->kit_pointer) {
						// Simulated arm: keep the wrist as the ray origin and use the
						// tracked controller orientation without an extra ray pitch.
					struct xrt_pose aim = device;
					kit_apply_component(&device, d->right, 0.0f, 0.0f, 0.0f,
						                    0.0f, &aim);
					out->pose.orientation = aim.orientation;
					out->pose.position = device.position;
					cv10_controller_aim_apply(out, &device.orientation, false, false, 0.0f);
				} else {
						// Use the official per-hand component origin, but keep the ray
						// aligned with the controller's button-face normal.
					if (d->right) {
						kit_apply_component(&device, true, 0.007f, -0.03894766f, 0.00949694f,
						                    d->kit_aim_pitch, &out->pose);
					} else {
						kit_apply_component(&device, false, 0.0f, -0.039f, -0.007f,
						                    d->kit_aim_pitch, &out->pose);
					}
				}
			} else {
				out->pose.orientation = pose.aim_orientation;
				cv10_controller_aim_apply(out, &pose.grip.pose.orientation, d->phone,
				                          d->phone_aims_from_top_edge, d->aim_pitch_degrees);
			}
		}
	} else if (d->kit) {
		// Kit hand offline (still warming up, HID stall or USB re-enumeration): keep a stable,
		// world-fixed pose so the controller stays visible instead of disappearing. Do NOT take
		// the head orientation here: the kit head is a drifting 3DoF IMU, so following it makes
		// the absent controller spin by itself. Use the same symmetric home the Java tracker
		// publishes.
		const struct xrt_quat identity = {0, 0, 0, 1};
		// Match the CF20 neutral wrist height and the Java tracker's default pose
		// (0.20 m out, 0.75 m below, 0.45 m in front) so the controller does not jump
		// when hand data arrives.
		const struct xrt_vec3 home = {d->right ? 0.20f : -0.20f, -0.75f, -0.45f};
		out->pose.orientation = identity;
		out->pose.position = home;
		out->relation_flags = XRT_SPACE_RELATION_ORIENTATION_VALID_BIT |
		                      XRT_SPACE_RELATION_ORIENTATION_TRACKED_BIT |
		                      XRT_SPACE_RELATION_POSITION_VALID_BIT |
		                      XRT_SPACE_RELATION_POSITION_TRACKED_BIT;
	}
	if (d->kit) {
		char live_lift[PROP_VALUE_MAX] = {0};
		float lift = d->kit_lift;
		if (__system_property_get("debug.cv10.kitlift", live_lift) > 0 && live_lift[0] != '\0') {
			lift = strtof(live_lift, NULL);
		}
		out->pose.position.y += lift;
		int64_t now = os_monotonic_get_ns();
		if (now - d->last_kit_pose_log_ns >= U_TIME_1S_IN_NS) {
			d->last_kit_pose_log_ns = now;
			U_LOG_I("CV10 kit %s %s pointer=%d valid=%d flags=0x%x p=(%.3f,%.3f,%.3f) q=(%.3f,%.3f,%.3f,%.3f)",
			        d->right ? "right" : "left", model ? "model" : name == XRT_INPUT_SIMPLE_AIM_POSE ? "aim" : "grip",
			        d->kit_pointer ? 1 : 0, d->orientation_valid ? 1 : 0, out->relation_flags,
			        out->pose.position.x, out->pose.position.y, out->pose.position.z,
			        out->pose.orientation.x, out->pose.orientation.y, out->pose.orientation.z, out->pose.orientation.w);
		}
	}
	os_thread_helper_unlock(&d->worker);
	return XRT_SUCCESS;
}

static xrt_result_t
controller_battery_status(struct xrt_device *xdev, bool *present, bool *charging, float *charge)
{
	struct cv10_controller *d = (struct cv10_controller *)xdev;
	os_thread_helper_lock(&d->worker);
	*present = report_is_fresh(d->report_ns) && d->battery_percent >= 0 && d->battery_percent <= 100;
	*charging = false;
	*charge = *present ? d->battery_percent * 0.01f : 0.0f;
	os_thread_helper_unlock(&d->worker);
	return XRT_SUCCESS;
}

static void
controller_destroy(struct xrt_device *xdev)
{
	struct cv10_controller *d = (struct cv10_controller *)xdev;
	os_thread_helper_destroy(&d->worker);
	m_relation_history_destroy(&d->history);
	m_relation_history_destroy(&d->phone_grip_history);
	u_device_free(xdev);
}

static struct xrt_device *
controller_create(bool kit, struct xrt_device *head, bool right, bool phone, bool buttons_only)
{
	struct xrt_tracking_origin *origin = head->tracking_origin;
	const bool cf20 = !kit && !phone;
	unsigned input_count = !kit ? CV10_TOTAL_INPUT_COUNT : CV10_KIT_INPUT_COUNT;
	struct cv10_controller *d =
	    U_DEVICE_ALLOCATE(struct cv10_controller, origin ? 0 : U_DEVICE_ALLOC_TRACKING_NONE, input_count, 0);
	if (d == NULL) {
		return NULL;
	}
	d->head = head;
	d->phone = phone;
	d->buttons_only = buttons_only;
	d->kit = kit;
	d->timing = !buttons_only && debug_get_log_option_cv10_hand_timing() <= U_LOGGING_DEBUG;
	d->right = right;
	struct xrt_device *xdev = &d->base;
	xdev->name = cf20 ? XRT_DEVICE_HUAWEI_CONTROLLER : phone ? XRT_DEVICE_CV10_PHONE : XRT_DEVICE_SIMPLE_CONTROLLER;
	xdev->device_type = right ? XRT_DEVICE_TYPE_RIGHT_HAND_CONTROLLER : XRT_DEVICE_TYPE_LEFT_HAND_CONTROLLER;
	xdev->supported.orientation_tracking = !buttons_only;
	xdev->tracking_origin = origin;
	if (d->kit) {
		xdev->supported.position_tracking = true;
		snprintf(xdev->str, sizeof(xdev->str), "Huawei CV10 6DoF %s controller", right ? "right" : "left");
		snprintf(xdev->serial, sizeof(xdev->serial), "Huawei-CV10-Kit-%s", right ? "right" : "left");
		// The OEM render model's tracking ring is tilted about X relative to the
		// render-model frame; measured from the ring vertices (normal +y:
		// right atan2(0.1294,0.9916)=7.43 deg, left 6.95 deg). A positive X
		// rotation levels it. Level the model only; ray/grip are separate.
		float ring_fix = right ? 7.43f : 6.95f;
		d->kit_model_fix[0] = kit_model_fix_degrees("debug.cv10.kitfix.x", ring_fix);
		d->kit_model_fix[1] = kit_model_fix_degrees("debug.cv10.kitfix.y", 0.0f);
		d->kit_model_fix[2] = kit_model_fix_degrees("debug.cv10.kitfix.z", 0.0f);
		// The ray leaves along the fused controller orientation; the official
		// per-hand aim offsets are applied below. Pitch stays calibratable:
		// the PC driver render-model JSON gives the aim as pitched -39.4 deg
		// from the render-model origin (grip is +20.6 deg).
		char aim[PROP_VALUE_MAX] = {0};
		__system_property_get("debug.cv10.aimpitch", aim);
		d->kit_aim_pitch = aim[0] != '\0' ? strtof(aim, NULL) * (float)M_PI / 180.0f
		                                  : -39.4f * (float)M_PI / 180.0f;
		char grip_pitch[PROP_VALUE_MAX] = {0};
		__system_property_get("debug.cv10.grippitch", grip_pitch);
		d->kit_grip_pitch = grip_pitch[0] != '\0' ? strtof(grip_pitch, NULL) * (float)M_PI / 180.0f
		                                          : d->kit_aim_pitch;
		// Residual height calibration of the whole kit controller, in metres
		// (world up). Applied to model, grip and aim together.
		char lift[PROP_VALUE_MAX] = {0};
		__system_property_get("debug.cv10.kitlift", lift);
		d->kit_lift = lift[0] != '\0' ? strtof(lift, NULL) : 0.0f;
		U_LOG_I("CV10 kit model calibration x=%.1f y=%.1f z=%.1f degrees aimPitch=%.1f gripPitch=%.1f lift=%.3f m",
		        d->kit_model_fix[0], d->kit_model_fix[1], d->kit_model_fix[2],
		        d->kit_aim_pitch * 180.0f / (float)M_PI, d->kit_grip_pitch * 180.0f / (float)M_PI, d->kit_lift);
	} else {
		snprintf(xdev->str, sizeof(xdev->str), "%s", cf20 ? "HUAWEI CF20" : buttons_only ? "CV10 Phone Other-Hand Buttons" : "CV10 Phone Controller");
		snprintf(xdev->serial, sizeof(xdev->serial), "%s", cf20 ? "Huawei-CV10-CF20" : buttons_only ? "Huawei-CV10-Phone-Buttons" : "Huawei-CV10-Phone");
	}
	u_device_populate_function_pointers(xdev, controller_pose, controller_destroy);
	xdev->update_inputs = controller_update_inputs;
	xdev->inputs[CV10_SELECT].name = XRT_INPUT_SIMPLE_SELECT_CLICK;
	xdev->inputs[CV10_MENU].name = XRT_INPUT_SIMPLE_MENU_CLICK;
	xdev->inputs[CV10_GRIP].name = XRT_INPUT_SIMPLE_GRIP_POSE;
	xdev->inputs[CV10_AIM].name = XRT_INPUT_SIMPLE_AIM_POSE;
	if (d->kit) {
		xdev->inputs[CV10_MODEL].name =
		    right ? XRT_INPUT_CV10_KIT_RIGHT_MODEL_POSE : XRT_INPUT_CV10_KIT_LEFT_MODEL_POSE;
		for (unsigned i = 0; i < ARRAY_SIZE(kit_inputs); i++) {
			xdev->inputs[CV10_KIT_TRIGGER_VALUE + i].name = kit_inputs[i];
		}
	}
	if (phone) {
		xdev->inputs[CV10_MODEL].name = XRT_INPUT_CV10_PHONE_MODEL_POSE;
		xdev->inputs[CV10_PAD_CLICK].name = XRT_INPUT_DAYDREAM_TOUCHPAD_CLICK;
		xdev->inputs[CV10_PAD_TOUCH].name = XRT_INPUT_DAYDREAM_TOUCHPAD_TOUCH;
		xdev->inputs[CV10_PAD_XY].name = XRT_INPUT_DAYDREAM_TOUCHPAD;
		xdev->inputs[CV10_PHONE_HUAWEI_PAD_TOUCH].name = XRT_INPUT_HUAWEI_TRACKPAD_TOUCH;
		xdev->inputs[CV10_PHONE_HUAWEI_PAD_XY].name = XRT_INPUT_HUAWEI_TRACKPAD;
		xdev->inputs[CV10_PHONE_HUAWEI_BACK].name = XRT_INPUT_HUAWEI_BACK_CLICK;
		xdev->inputs[CV10_PHONE_HUAWEI_TRIGGER].name = XRT_INPUT_HUAWEI_TRIGGER_CLICK;
		xdev->inputs[CV10_PHONE_HUAWEI_TRIGGER_VALUE].name = XRT_INPUT_HUAWEI_TRIGGER_VALUE;
		xdev->inputs[CV10_PHONE_HUAWEI_PAD_CLICK].name = XRT_INPUT_HUAWEI_TRACKPAD_CLICK;
		xdev->inputs[CV10_PHONE_ALVR_GRIP].name = XRT_INPUT_CV10_PHONE_ALVR_GRIP_POSE;
	}
	if (!d->kit) {
		for (unsigned i = 0; i < ARRAY_SIZE(touch_inputs); i++) {
			xdev->inputs[CV10_PHONE_INPUT_COUNT + i].name = touch_inputs[i];
		}
	}
	if (cf20) {
		xdev->supported.battery_status = true;
		xdev->get_battery_status = controller_battery_status;
		xdev->inputs[CV10_MODEL].name = XRT_INPUT_CV10_CF20_MODEL_POSE;
		xdev->inputs[CV10_HOME].name = XRT_INPUT_HUAWEI_HOME_CLICK;
		xdev->inputs[CV10_BACK].name = XRT_INPUT_HUAWEI_BACK_CLICK;
		xdev->inputs[CV10_VOLUME_UP].name = XRT_INPUT_HUAWEI_VOLUME_UP_CLICK;
		xdev->inputs[CV10_VOLUME_DOWN].name = XRT_INPUT_HUAWEI_VOLUME_DOWN_CLICK;
		xdev->inputs[CV10_TRIGGER].name = XRT_INPUT_HUAWEI_TRIGGER_CLICK;
		xdev->inputs[CV10_TRIGGER_VALUE].name = XRT_INPUT_HUAWEI_TRIGGER_VALUE;
		xdev->inputs[CV10_PAD_CLICK].name = XRT_INPUT_HUAWEI_TRACKPAD_CLICK;
		xdev->inputs[CV10_PAD_TOUCH].name = XRT_INPUT_HUAWEI_TRACKPAD_TOUCH;
		xdev->inputs[CV10_PAD_XY].name = XRT_INPUT_HUAWEI_TRACKPAD;
	}
	for (size_t i = 0; i < input_count; i++) {
		xdev->inputs[i].active = false;
	}

	if (os_thread_helper_init(&d->worker) != 0) {
		u_device_free(xdev);
		return NULL;
	}
	m_relation_history_create(&d->history);
	if (phone) m_relation_history_create(&d->phone_grip_history);
	if (d->history == NULL || (phone && d->phone_grip_history == NULL) ||
	    os_thread_helper_start(&d->worker, controller_worker, d) != 0) {
		controller_destroy(xdev);
		return NULL;
	}
	U_LOG_I("Configured %s as an OpenXR controller", xdev->str);
	return xdev;
}

/* Device kinds matching Cv10ControllerRoles.DEVICE_*; -1 stored means automatic. */
enum
{
	CV10_DEV_NONE = 0,
	CV10_DEV_PHONE = 1,
	CV10_DEV_CF20 = 2,
	CV10_DEV_KIT = 3,
	CV10_DEV_LEGACY = -2, /* desired sentinel: legacy CF20/phone dynamic assignment */
};

static bool
query_hand_devices(int stored[2], int effective[2])
{
	JavaVM *vm = (JavaVM *)android_globals_get_vm();
	jobject context = android_globals_get_context();
	if (!vm || !context) return false;
	JNIEnv *env = NULL;
	bool attached = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_EDETACHED;
	if (attached && (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return false;
	bool ok = false;
	if (env && (*env)->PushLocalFrame(env, 16) == JNI_OK) {
		jclass cls = cv10_load_java_class(env, context,
		                                  "org.freedesktop.monado.auxiliary.Cv10ControllerRoles");
		if (!clear_exception(env) && cls) {
			jmethodID method = (*env)->GetStaticMethodID(env, cls, "handDeviceSelection",
			                                             "(Landroid/content/Context;)[I");
			if (method) {
				jintArray selection = (*env)->CallStaticObjectMethod(env, cls, method, context);
				if (!clear_exception(env) && selection) {
					jint values[4];
					(*env)->GetIntArrayRegion(env, selection, 0, 4, values);
					if (!clear_exception(env)) {
						stored[0] = values[0];
						stored[1] = values[1];
						effective[0] = values[2];
						effective[1] = values[3];
						ok = true;
					}
				}
			}
		}
		(*env)->PopLocalFrame(env, NULL);
	}
	if (env) clear_exception(env);
	if (attached) (*vm)->DetachCurrentThread(vm);
	return ok;
}

static xrt_result_t
controller_roles(struct xrt_system_devices *xsysd, struct xrt_system_roles *out)
{
	struct cv10_controller *anchor = NULL;
	for (unsigned i = 0; i < xsysd->static_xdev_count; ++i) {
		struct cv10_controller *d = (struct cv10_controller *)xsysd->static_xdevs[i];
		if (xsysd->static_xdevs[i]->update_inputs == controller_update_inputs &&
		    d->static_get_roles != NULL) {
			anchor = d;
			break;
		}
	}
	if (anchor == NULL) return XRT_ERROR_DEVICE_CREATION_FAILED;
	xrt_result_t result = anchor->static_get_roles(xsysd, out);
	if (result != XRT_SUCCESS) return result;

	/* Per-hand device picks from the main menu, queried before taking locks
	 * so a menu change (or a pad swap) applies on the next roles revision. */
	int stored[2] = {-1, -1}, effective[2] = {0, 0};
	bool have_selection = query_hand_devices(stored, effective);
	bool kit_connected = have_selection && cv10_kit_connected();
	int desired[2];
	for (int side = 0; side < 2; side++) {
		if (!have_selection) {
			desired[side] = CV10_DEV_LEGACY;
		} else if (stored[side] != -1) {
			desired[side] = stored[side];
		} else if (kit_connected) {
			desired[side] = CV10_DEV_KIT;
		} else {
			desired[side] = CV10_DEV_LEGACY;
		}
	}

	struct cv10_controller *cf = anchor->has_cf20
	                                 ? (struct cv10_controller *)xsysd->static_xdevs[anchor->cf20_index]
	                                 : NULL;
	struct cv10_controller *phone = anchor->has_phone
	                                    ? (struct cv10_controller *)xsysd->static_xdevs[anchor->phone_index]
	                                    : NULL;
	struct cv10_controller *kit_left = anchor->kit_left_index >= 0
	                                       ? (struct cv10_controller *)xsysd->static_xdevs[anchor->kit_left_index]
	                                       : NULL;
	struct cv10_controller *kit_right = anchor->kit_right_index >= 0
	                                        ? (struct cv10_controller *)xsysd->static_xdevs[anchor->kit_right_index]
	                                        : NULL;

	/* Always take the locks in source order. Workers only take their own lock. */
	struct cv10_controller *locked[4];
	unsigned locked_count = 0;
	{
		struct cv10_controller *candidates[4] = {cf, phone, kit_left, kit_right};
		int32_t indices[4] = {anchor->has_cf20 ? (int32_t)anchor->cf20_index : -1,
		                      anchor->has_phone ? (int32_t)anchor->phone_index : -1,
		                      anchor->kit_left_index, anchor->kit_right_index};
		for (int a = 0; a < 4; a++) {
			int best = -1;
			for (int k = 0; k < 4; k++) {
				if (candidates[k] && (best < 0 || indices[k] < indices[best])) best = k;
			}
			if (best < 0) break;
			os_thread_helper_lock(&candidates[best]->worker);
			locked[locked_count++] = candidates[best];
			candidates[best] = NULL;
		}
	}

	bool cf_ready = cf && report_is_fresh(cf->report_ns);
	bool phone_ready = phone && report_is_fresh(phone->report_ns);
	// The locator can be connected while its hand controllers are asleep or
	// between HID reports. Keep the paired kit slots assigned so the controller
	// devices can publish their stable fallback poses until input resumes.
	bool kit_left_ready = kit_left != NULL && kit_connected;
	bool kit_right_ready = kit_right != NULL && kit_connected;
	bool swap = cf && cf->mode == 2;

	/* Legacy dynamic assignment (CF20 + phone only), preserved verbatim for
	 * automatic hands and as the fallback when a wanted device is absent. */
	int32_t legacy_left = -1, legacy_right = -1;
	if (cf_ready) {
		if (swap) legacy_left = (int32_t)anchor->cf20_index;
		else legacy_right = (int32_t)anchor->cf20_index;
	}
	if (phone_ready) {
		if (legacy_right < 0) legacy_right = (int32_t)anchor->phone_index;
		else legacy_left = (int32_t)anchor->phone_index;
	}

	int32_t picked[2] = {-1, -1};
	for (int side = 0; side < 2; side++) {
		int32_t kit_side = side == 0 ? (kit_left_ready ? anchor->kit_left_index : -1)
		                             : (kit_right_ready ? anchor->kit_right_index : -1);
		int32_t candidate = -1;
		if (desired[side] == CV10_DEV_LEGACY) {
			candidate = side == 0 ? legacy_left : legacy_right;
		} else if (desired[side] == CV10_DEV_PHONE) {
			candidate = phone_ready ? (int32_t)anchor->phone_index : -1;
		} else if (desired[side] == CV10_DEV_CF20) {
			candidate = cf_ready ? (int32_t)anchor->cf20_index : -1;
		} else if (desired[side] == CV10_DEV_KIT) {
			candidate = kit_side;
		}
		if (candidate >= 0 && (candidate == picked[0] || candidate == picked[1])) candidate = -1;
		if (candidate < 0 && desired[side] != CV10_DEV_NONE) {
			int32_t fallbacks[4] = {side == 0 ? legacy_left : legacy_right, kit_side,
			                        phone_ready ? (int32_t)anchor->phone_index : -1,
			                        cf_ready ? (int32_t)anchor->cf20_index : -1};
			for (int f = 0; f < 4; f++) {
				int32_t c = fallbacks[f];
				if (c >= 0 && c != picked[0] && c != picked[1]) {
					candidate = c;
					break;
				}
			}
		}
		picked[side] = candidate;
	}
	int32_t left = picked[0], right = picked[1];

	if (left < 0 && phone && phone_ready && phone->secondary_requested) {
		left = anchor->secondary_index;
	}
	if (left != anchor->roles.left || right != anchor->roles.right) {
		U_LOG_I("CV10 controller roles left=%d right=%d kitConnected=%d kitReports=%d/%d",
		        left, right, kit_connected ? 1 : 0, kit_left_ready ? 1 : 0, kit_right_ready ? 1 : 0);
		anchor->roles.generation_id++;
		anchor->roles.left = left;
		anchor->roles.right = right;
		if (cf) {
			/* Kit devices keep the physical side they were created with;
			 * CF20/phone flip to the hand they now serve. */
			bool cf_right = right == (int32_t)anchor->cf20_index;
			if (left == (int32_t)anchor->cf20_index) cf_right = false;
			if (right != (int32_t)anchor->cf20_index && left != (int32_t)anchor->cf20_index) {
				cf_right = !swap;
			}
			if (cf->right != cf_right) {
				cf->right = cf_right;
				clear_pose_history_locked(cf);
			}
		}
		if (phone && phone_ready) {
			bool phone_right = anchor->has_phone && right == (int32_t)anchor->phone_index;
			if (phone->right != phone_right) {
				phone->right = phone_right;
				clear_pose_history_locked(phone);
			}
		}
	}
	out->left = left;
	out->right = right;
	out->generation_id = anchor->roles.generation_id;
	while (locked_count > 0) {
		os_thread_helper_unlock(&locked[--locked_count]->worker);
	}
	return XRT_SUCCESS;
}

void
cv10_install_controller_roles(struct xrt_system_devices *xsysd)
{
	struct cv10_controller *cf = NULL, *phone = NULL, *kit_left = NULL, *kit_right = NULL;
	unsigned cf_index = 0, phone_index = 0;
	int32_t kit_left_index = -1, kit_right_index = -1, secondary_index = -1;
	for (unsigned i = 0; i < xsysd->static_xdev_count; ++i) {
		struct xrt_device *xdev = xsysd->static_xdevs[i];
		if (xdev->update_inputs != controller_update_inputs) continue;
		struct cv10_controller *d = (struct cv10_controller *)xdev;
		if (xdev->name == XRT_DEVICE_HUAWEI_CONTROLLER) {
			cf = d;
			cf_index = i;
		} else if (d->buttons_only) {
			secondary_index = (int32_t)i;
		} else if (d->phone) {
			phone = d;
			phone_index = i;
		} else if (d->kit) {
			if (d->right) {
				kit_right = d;
				kit_right_index = (int32_t)i;
			} else {
				kit_left = d;
				kit_left_index = (int32_t)i;
			}
		}
	}
	struct cv10_controller *anchor = cf ? cf : phone ? phone : kit_left ? kit_left : kit_right;
	if (anchor == NULL) return;
	anchor->roles = (struct xrt_system_roles)XRT_SYSTEM_ROLES_INIT;
	anchor->roles.generation_id = 1;
	anchor->has_cf20 = cf != NULL;
	anchor->cf20_index = cf_index;
	anchor->has_phone = phone != NULL;
	anchor->phone_index = phone_index;
	anchor->kit_left_index = kit_left_index;
	anchor->kit_right_index = kit_right_index;
	anchor->secondary_index = secondary_index;
	anchor->static_get_roles = xsysd->get_roles;
	xsysd->get_roles = controller_roles;
}

struct xrt_device *
cv10_controller_create(struct xrt_device *head, bool phone)
{
	return controller_create(false, head, !phone, phone, false);
}

struct xrt_device *
cv10_kit_controller_create(struct xrt_device *head, bool right)
{
	return controller_create(true, head, right, false, false);
}


struct xrt_device *
cv10_phone_buttons_create(struct xrt_device *head)
{
	return controller_create(false, head, false, true, true);
}
