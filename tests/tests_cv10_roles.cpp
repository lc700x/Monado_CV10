// SPDX-License-Identifier: GPL-3.0-or-later
#include "catch_amalgamated.hpp"
#include "android/cv10_roles.h"

/* Device indices used by the fixtures. */
static const int32_t PHONE = 3;
static const int32_t CF20 = 4;
static const int32_t KIT_LEFT = 5;
static const int32_t KIT_RIGHT = 6;

/*
 * The arrangement the Java side resolves: the phone keeps the hand it was
 * assigned and the CF20 takes the other one, unless the other hand already
 * owns that device.
 */
static void
arrangement(int stored_left,
            int stored_right,
            bool phone_right,
            int *effective_left,
            int *effective_right)
{
	const int phone = CV10_ROLE_PHONE;
	const int cf20 = CV10_ROLE_CF20;
	const int other_left = stored_right;
	const int other_right = stored_left;
	if (stored_left != CV10_ROLE_AUTO) {
		*effective_left = stored_left;
	} else if (phone_right == false) {
		*effective_left = (other_left == phone) ? cf20 : phone;
	} else {
		*effective_left = (other_left == cf20) ? phone : cf20;
	}
	if (stored_right != CV10_ROLE_AUTO) {
		*effective_right = stored_right;
	} else if (phone_right == true) {
		*effective_right = (other_right == phone) ? cf20 : phone;
	} else {
		*effective_right = (other_right == cf20) ? phone : cf20;
	}
}

static struct cv10_roles_input
make_input(int stored_left,
           int stored_right,
           bool phone_right,
           bool phone_ready,
           bool cf_ready,
           bool kit_connected)
{
	struct cv10_roles_input in = {};
	in.stored[0] = stored_left;
	in.stored[1] = stored_right;
	in.have_selection = true;
	in.kit_connected = kit_connected;
	in.phone_ready = phone_ready;
	in.cf_ready = cf_ready;
	in.phone_index = PHONE;
	in.cf20_index = CF20;
	in.kit_index[0] = kit_connected ? KIT_LEFT : -1;
	in.kit_index[1] = kit_connected ? KIT_RIGHT : -1;
	arrangement(stored_left, stored_right, phone_right, &in.effective[0], &in.effective[1]);
	/* The legacy dynamic assignment: the CF20 on the right, the phone on the
	 * left, and the phone alone takes the right when the CF20 is silent. */
	if (cf_ready) {
		in.legacy[1] = CF20;
		in.legacy[0] = phone_ready ? PHONE : -1;
	} else if (phone_ready) {
		in.legacy[1] = PHONE;
		in.legacy[0] = -1;
	} else {
		in.legacy[0] = -1;
		in.legacy[1] = -1;
	}
	return in;
}

TEST_CASE("CV10 roles keep the phone and the CF20 on opposite hands", "[cv10]")
{
	int32_t out[2] = {-1, -1};

	SECTION("nothing pinned keeps the legacy arrangement")
	{
		auto in = make_input(CV10_ROLE_AUTO, CV10_ROLE_AUTO, false, true, true, false);
		cv10_roles_resolve(&in, out);
		CHECK(out[0] == PHONE);
		CHECK(out[1] == CF20);
	}
	SECTION("a phone pinned to the right hand moves the CF20 to the left")
	{
		auto in = make_input(CV10_ROLE_AUTO, CV10_ROLE_PHONE, true, true, true, false);
		cv10_roles_resolve(&in, out);
		CHECK(out[0] == CF20);
		CHECK(out[1] == PHONE);
	}
	SECTION("a phone pinned to the left hand leaves the CF20 on the right")
	{
		auto in = make_input(CV10_ROLE_PHONE, CV10_ROLE_AUTO, false, true, true, false);
		cv10_roles_resolve(&in, out);
		CHECK(out[0] == PHONE);
		CHECK(out[1] == CF20);
	}
	SECTION("a CF20 pinned to one hand pushes the phone to the other")
	{
		auto in = make_input(CV10_ROLE_CF20, CV10_ROLE_AUTO, false, true, true, false);
		cv10_roles_resolve(&in, out);
		CHECK(out[0] == CF20);
		CHECK(out[1] == PHONE);
	}
}

TEST_CASE("CV10 roles never hand a device to two hands", "[cv10]")
{
	int32_t out[2] = {-1, -1};

	SECTION("the pinned hand wins over the automatic one")
	{
		auto in = make_input(CV10_ROLE_CF20, CV10_ROLE_PHONE, true, true, true, false);
		cv10_roles_resolve(&in, out);
		CHECK(out[0] == CF20);
		CHECK(out[1] == PHONE);
	}
	SECTION("a silent CF20 leaves its hand empty instead of stealing the phone")
	{
		auto in = make_input(CV10_ROLE_CF20, CV10_ROLE_PHONE, true, true, false, false);
		cv10_roles_resolve(&in, out);
		CHECK(out[0] == -1);
		CHECK(out[1] == PHONE);
	}
	SECTION("an automatic hand falls back to the kit")
	{
		auto in = make_input(CV10_ROLE_CF20, CV10_ROLE_PHONE, true, true, false, true);
		cv10_roles_resolve(&in, out);
		CHECK(out[0] == KIT_LEFT);
		CHECK(out[1] == PHONE);
	}
}

TEST_CASE("CV10 roles keep the kit on its own hands", "[cv10]")
{
	int32_t out[2] = {-1, -1};

	SECTION("the kit takes both automatic hands")
	{
		auto in = make_input(CV10_ROLE_AUTO, CV10_ROLE_AUTO, false, true, true, true);
		cv10_roles_resolve(&in, out);
		CHECK(out[0] == KIT_LEFT);
		CHECK(out[1] == KIT_RIGHT);
	}
	SECTION("a phone pinned to one hand leaves the other hand to the CF20")
	{
		auto in = make_input(CV10_ROLE_AUTO, CV10_ROLE_PHONE, true, true, true, true);
		cv10_roles_resolve(&in, out);
		CHECK(out[0] == CF20);
		CHECK(out[1] == PHONE);
	}
	SECTION("a pinned kit hand is never taken over")
	{
		auto in = make_input(CV10_ROLE_KIT, CV10_ROLE_AUTO, false, true, true, true);
		cv10_roles_resolve(&in, out);
		CHECK(out[0] == KIT_LEFT);
		CHECK(out[1] == KIT_RIGHT);
	}
	SECTION("a hand switched off stays empty")
	{
		auto in = make_input(CV10_ROLE_NONE, CV10_ROLE_PHONE, true, true, true, true);
		cv10_roles_resolve(&in, out);
		CHECK(out[0] == -1);
		CHECK(out[1] == PHONE);
	}
}
