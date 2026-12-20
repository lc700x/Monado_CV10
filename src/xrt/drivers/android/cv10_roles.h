// SPDX-License-Identifier: BSL-1.0
#pragma once

#include <stdbool.h>
#include <stdint.h>

/*
 * Hand assignment for the CV10 controllers.
 *
 * The Java side owns the arrangement: it knows which device the user pinned
 * to which hand and it resolves the automatic hands (the phone keeps the hand
 * it was assigned and the CF20 takes the other one). This module turns that
 * description into the device index of each hand and keeps the device that
 * owns a hand from being taken away by the other hand.
 */

/* Device kinds; they match Cv10ControllerRoles.DEVICE_*. */
enum cv10_role_device {
	CV10_ROLE_NONE = 0,
	CV10_ROLE_PHONE = 1,
	CV10_ROLE_CF20 = 2,
	CV10_ROLE_KIT = 3,
	/* Not pinned: resolve the hand from the arrangement. */
	CV10_ROLE_AUTO = -1,
};

struct cv10_roles_input {
	/* Per-hand device pins; CV10_ROLE_AUTO means automatic. */
	int stored[2];
	/* The arrangement the Java side resolved; CV10_ROLE_AUTO means unknown. */
	int effective[2];
	/* Whether the Java side answered at all. */
	bool have_selection;
	/* Whether the 6DoF kit is connected. */
	bool kit_connected;
	/* Whether the phone and the CF20 are reporting. */
	bool phone_ready;
	bool cf_ready;
	/* Device indices; -1 when the device does not exist. */
	int32_t phone_index;
	int32_t cf20_index;
	/* The kit hand of each side; -1 when the kit does not serve that hand. */
	int32_t kit_index[2];
	/* The dynamic legacy assignment (CF20 and phone only) per side. */
	int32_t legacy[2];
};

/*
 * Resolve the device index of the left and the right hand. A hand without a
 * device gets -1. A pinned hand wins over an automatic one, so a phone pinned
 * to one hand keeps it and the CF20 follows to the other hand.
 */
void cv10_roles_resolve(const struct cv10_roles_input *in, int32_t out[2]);
