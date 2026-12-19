// SPDX-License-Identifier: BSL-1.0
#pragma once

#include <GLES3/gl3.h>
#include <openxr/openxr.h>

#include <array>
#include <vector>

namespace cv10_launcher {

// All methods run on the launcher render thread with the session's EGL context current.
class ControllerModels
{
public:
	void initialize(XrInstance instance);
	void mark_changed() { changed = true; }
	void update(XrSession session, XrSpace base, XrTime time, const std::array<XrPath, 2> &hands);
	void draw(GLint position_uniform, GLint orientation_uniform) const;
	void reset();

private:
	struct Model
	{
		XrRenderModelIdEXT id = XR_NULL_RENDER_MODEL_ID_EXT;
		XrPath hand = XR_NULL_PATH;
		XrRenderModelEXT handle = XR_NULL_HANDLE;
		XrSpace space = XR_NULL_HANDLE;
		XrPosef pose{};
		GLuint vao = 0;
		GLuint buffer = 0;
		GLsizei vertices = 0;
		bool visible = false;
	};

	void discover(XrSession session, const std::array<XrPath, 2> &hands);
	bool load(XrSession session, Model &model);
	void release(Model &model);

	PFN_xrEnumerateInteractionRenderModelIdsEXT enumerate = nullptr;
	PFN_xrCreateRenderModelEXT create = nullptr;
	PFN_xrDestroyRenderModelEXT destroy = nullptr;
	PFN_xrGetRenderModelPoseTopLevelUserPathEXT user_path = nullptr;
	PFN_xrGetRenderModelPropertiesEXT properties = nullptr;
	PFN_xrCreateRenderModelAssetEXT create_asset = nullptr;
	PFN_xrDestroyRenderModelAssetEXT destroy_asset = nullptr;
	PFN_xrGetRenderModelAssetDataEXT read_asset = nullptr;
	PFN_xrCreateRenderModelSpaceEXT create_space = nullptr;
	std::vector<Model> models;
	bool supported = false;
	bool changed = true;
};

} // namespace cv10_launcher
