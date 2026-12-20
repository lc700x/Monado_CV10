// SPDX-License-Identifier: BSL-1.0
#include "cv10_roles.h"

#include <string.h>

static bool
taken(const int32_t picked[2], int32_t index)
{
	return index >= 0 && (index == picked[0] || index == picked[1]);
}

static int32_t
device_index(const struct cv10_roles_input *in, int kind, int side)
{
	switch (kind) {
	case CV10_ROLE_PHONE: return in->phone_ready ? in->phone_index : -1;
	case CV10_ROLE_CF20: return in->cf_ready ? in->cf20_index : -1;
	case CV10_ROLE_KIT: return in->kit_index[side];
	default: return -1;
	}
}

/*
 * What a hand asks for. A pinned hand names its device; an automatic hand
 * follows the arrangement, except when the 6DoF kit is connected and the phone
 * was not pinned to a hand: the kit then serves the automatic hand on its
 * own. A phone pinned to one hand means the other hand belongs to the CF20.
 */
static int
wanted_device(const struct cv10_roles_input *in, int side)
{
	if (!in->have_selection) return CV10_ROLE_AUTO;
	if (in->stored[side] != CV10_ROLE_AUTO) return in->stored[side];
	const bool phone_pinned = in->stored[0] == CV10_ROLE_PHONE || in->stored[1] == CV10_ROLE_PHONE;
	if (in->kit_connected && !phone_pinned) return CV10_ROLE_KIT;
	return CV10_ROLE_AUTO;
}

void
cv10_roles_resolve(const struct cv10_roles_input *in, int32_t out[2])
{
	int wanted[2];
	int32_t picked[2] = {-1, -1};
	for (int side = 0; side < 2; side++) {
		wanted[side] = wanted_device(in, side);
	}

	/* Phase 1: the hands that name a device take it first, so an automatic
	 * hand can never take the device a pinned hand owns. */
	for (int side = 0; side < 2; side++) {
		if (wanted[side] == CV10_ROLE_AUTO) continue;
		int32_t candidate = device_index(in, wanted[side], side);
		if (taken(picked, candidate)) candidate = -1;
		picked[side] = candidate;
	}

	/* Phase 2: the automatic hands follow the arrangement the Java side
	 * resolved: the phone keeps the hand it was assigned and the CF20 takes
	 * the other one, so the CF20 follows the phone between hands. */
	for (int side = 0; side < 2; side++) {
		if (wanted[side] != CV10_ROLE_AUTO) continue;
		int32_t candidate = device_index(in, in->have_selection ? in->effective[side] : CV10_ROLE_NONE, side);
		if (taken(picked, candidate)) candidate = -1;
		picked[side] = candidate;
	}

	/* Phase 3: a hand still without a device falls back to the other
	 * available controllers. */
	for (int side = 0; side < 2; side++) {
		if (picked[side] >= 0 || wanted[side] == CV10_ROLE_NONE) continue;
		const int32_t fallbacks[4] = {in->legacy[side], in->kit_index[side],
		                              in->phone_ready ? in->phone_index : -1,
		                              in->cf_ready ? in->cf20_index : -1};
		for (int f = 0; f < 4; f++) {
			if (fallbacks[f] >= 0 && !taken(picked, fallbacks[f])) {
				picked[side] = fallbacks[f];
				break;
			}
		}
	}

	out[0] = picked[0];
	out[1] = picked[1];
}
