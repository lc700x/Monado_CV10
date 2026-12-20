// SPDX-License-Identifier: BSL-1.0
#pragma once

#include <openxr/openxr.h>

#include <algorithm>
#include <cmath>

namespace cv10_launcher {

inline XrVector3f
operator+(XrVector3f a, XrVector3f b)
{
	return {a.x + b.x, a.y + b.y, a.z + b.z};
}

inline XrVector3f
operator-(XrVector3f a, XrVector3f b)
{
	return {a.x - b.x, a.y - b.y, a.z - b.z};
}

inline XrVector3f
operator*(XrVector3f v, float s)
{
	return {v.x * s, v.y * s, v.z * s};
}

inline float
dot(XrVector3f a, XrVector3f b)
{
	return a.x * b.x + a.y * b.y + a.z * b.z;
}

inline XrVector3f
cross(XrVector3f a, XrVector3f b)
{
	return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x};
}

inline XrVector3f
unit(XrVector3f v)
{
	const float length = std::sqrt(dot(v, v));
	return length > 0.00001f ? v * (1.0f / length) : XrVector3f{};
}

inline XrVector3f
rotate(XrQuaternionf q, XrVector3f v)
{
	const XrVector3f axis{q.x, q.y, q.z};
	const XrVector3f t = cross(axis, v) * 2.0f;
	return v + t * q.w + cross(axis, t);
}

inline XrQuaternionf
conjugate(XrQuaternionf q)
{
	return {-q.x, -q.y, -q.z, q.w};
}

inline XrQuaternionf
multiply(XrQuaternionf a, XrQuaternionf b)
{
	const XrVector3f v{a.x, a.y, a.z};
	const XrVector3f w{b.x, b.y, b.z};
	const auto axis = w * a.w + v * b.w + cross(v, w);
	return {axis.x, axis.y, axis.z, a.w * b.w - dot(v, w)};
}

struct Aim
{
	XrVector3f origin;
	XrVector3f forward;
};

struct PanelHit
{
	XrVector3f point{};
	float x = 0;
	float y = 0;
	bool valid = false;
};

inline PanelHit
intersect_panel(const Aim &aim, XrPosef panel, float width, float height)
{
	const auto inverse = conjugate(panel.orientation);
	const auto from = rotate(inverse, aim.origin - panel.position);
	const auto ray = rotate(inverse, aim.forward);
	if (ray.z >= -0.00001f || from.z <= 0.0f) {
		return {};
	}
	const float distance = -from.z / ray.z;
	const auto hit = from + ray * distance;
	const float x = hit.x * 2.0f / width;
	const float y = -hit.y * 2.0f / height;
	return {aim.origin + aim.forward * distance, x, y, std::abs(x) <= 1.0f && std::abs(y) <= 1.0f};
}

struct Pointer
{
	XrVector3f beam_start{};
	XrVector3f beam_end{};
	XrVector3f ring_center{};
	XrVector3f ring_right{};
	XrVector3f ring_up{};
	float ring_size = 0;
	float ring_alpha = 0;
	float ring_selection = 0;
	bool near_hit = false;
};

inline Pointer
pointer_geometry(const Aim &aim, const PanelHit &hit, float selection)
{
	constexpr float far_distance = 7.0f;
	constexpr float beam_offset = 0.10f;
	constexpr float visible_beam_length = 0.35f;
	// The ring is a billboard around the ray. With fixed world X/Y axes it was
	// coplanar with a tilted panel only on one half, so half the ring was
	// depth-rejected and it looked like a half circle.
	auto right = unit(cross(aim.forward, XrVector3f{0, 1, 0}));
	if (dot(right, right) < 0.0001f) right = XrVector3f{1, 0, 0};
	const auto up = unit(cross(right, aim.forward));
	const float distance = dot(hit.point - aim.origin, aim.forward);
	if (hit.valid && distance < far_distance) {
		const float start_distance = std::min(beam_offset, distance);
		const auto start = aim.origin + aim.forward * start_distance;
		const auto beam_end = aim.origin + aim.forward * std::min(distance, visible_beam_length);
		const float selection_scale = 1.0f - 0.17f * selection;
		// The cursor ring and its glow read as a small spot at panel distance,
		// so the whole billboard is twice as large as the first launcher build.
		const float ring_size = std::clamp(distance * 0.054f, 0.018f, 0.24f) * selection_scale;
		return {start, beam_end, hit.point, right, up,
		        ring_size, 1.0f, selection, true};
	}
	const auto start = aim.origin + aim.forward * beam_offset;
	const auto far_point = start + aim.forward * visible_beam_length;
	return {start, far_point, far_point, right, up, 0.0f, 0.0f, selection, false};
}

} // namespace cv10_launcher
