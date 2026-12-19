// SPDX-License-Identifier: BSL-1.0

#include "cv10_launcher_models.hpp"
#include "cv10_launcher_pointer.hpp"

#include <android/log.h>

#define CGLTF_IMPLEMENTATION
#include <cgltf.h>

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <type_traits>

namespace cv10_launcher {
namespace {

constexpr char tag[] = "Cv10SpatialLauncher";
constexpr uint32_t max_model_count = 64;
constexpr uint32_t max_asset_bytes = 16 * 1024 * 1024;
constexpr size_t max_vertices = 512 * 1024;

struct Vertex
{
	XrVector3f position;
	XrVector3f color;
};

bool
in_scene(const cgltf_node &node, const cgltf_scene &scene)
{
	const cgltf_node *root = &node;
	while (root->parent != nullptr) root = root->parent;
	for (size_t i = 0; i < scene.nodes_count; ++i) {
		if (root == scene.nodes[i]) return true;
	}
	return false;
}

bool
append_primitive(const cgltf_primitive &part, const float (&transform)[16], std::vector<Vertex> &vertices)
{
	const auto *positions = cgltf_find_accessor(&part, cgltf_attribute_type_position, 0);
	if (part.type != cgltf_primitive_type_triangles || positions == nullptr) return false;
	const size_t count = part.indices ? part.indices->count : positions->count;
	if (count % 3 != 0 || count > max_vertices - vertices.size()) return false;
	XrVector3f color{0.75f, 0.75f, 0.75f};
	if (part.material && part.material->has_pbr_metallic_roughness) {
		const auto &base = part.material->pbr_metallic_roughness.base_color_factor;
		color = {base[0], base[1], base[2]};
	}
	const auto *colors = cgltf_find_accessor(&part, cgltf_attribute_type_color, 0);
	const size_t first = vertices.size();
	for (size_t i = 0; i < count; ++i) {
		const size_t index = part.indices ? cgltf_accessor_read_index(part.indices, i) : i;
		float p[3];
		if (index >= positions->count || !cgltf_accessor_read_float(positions, index, p, 3)) return false;
		Vertex v{{transform[0] * p[0] + transform[4] * p[1] + transform[8] * p[2] + transform[12],
		          transform[1] * p[0] + transform[5] * p[1] + transform[9] * p[2] + transform[13],
		          transform[2] * p[0] + transform[6] * p[1] + transform[10] * p[2] + transform[14]},
		         color};
		float factor[4];
		if (colors && cgltf_accessor_read_float(colors, index, factor, 4)) {
			v.color = {color.x * factor[0], color.y * factor[1], color.z * factor[2]};
		}
		vertices.push_back(v);
	}
	const auto light = unit({-0.4f, 0.75f, 0.5f});
	for (size_t i = first; i < vertices.size(); i += 3) {
		const auto normal = unit(cross(vertices[i + 1].position - vertices[i].position,
		                               vertices[i + 2].position - vertices[i].position));
		const float shade = 0.55f + 0.45f * std::max(0.0f, dot(normal, light));
		for (size_t vertex = i; vertex < i + 3; ++vertex) vertices[vertex].color = vertices[vertex].color * shade;
	}
	return true;
}

std::vector<Vertex>
read_mesh(const std::vector<uint8_t> &bytes)
{
	cgltf_options options{};
	cgltf_data *raw = nullptr;
	if (cgltf_parse(&options, bytes.data(), bytes.size(), &raw) != cgltf_result_success) return {};
	const std::unique_ptr<cgltf_data, decltype(&cgltf_free)> glb(raw, cgltf_free);
	if (glb->file_type != cgltf_file_type_glb || glb->buffers_count != 1 || glb->buffers[0].uri ||
	    glb->scenes_count == 0 || cgltf_load_buffers(&options, glb.get(), nullptr) != cgltf_result_success ||
	    cgltf_validate(glb.get()) != cgltf_result_success) {
		return {};
	}
	const auto &scene = glb->scene ? *glb->scene : glb->scenes[0];
	std::vector<Vertex> vertices;
	for (size_t i = 0; i < glb->nodes_count; ++i) {
		const auto &node = glb->nodes[i];
		if (!node.mesh || !in_scene(node, scene)) continue;
		float transform[16];
		cgltf_node_transform_world(&node, transform);
		for (size_t j = 0; j < node.mesh->primitives_count; ++j) {
			if (!append_primitive(node.mesh->primitives[j], transform, vertices)) return {};
		}
	}
	return vertices;
}

} // namespace

void
ControllerModels::initialize(XrInstance instance)
{
	const auto bind = [instance](auto &function, const char *name) {
		PFN_xrVoidFunction candidate = nullptr;
		if (XR_FAILED(xrGetInstanceProcAddr(instance, name, &candidate)) || candidate == nullptr) return false;
		function = reinterpret_cast<std::decay_t<decltype(function)>>(candidate);
		return true;
	};
	supported = bind(enumerate, "xrEnumerateInteractionRenderModelIdsEXT") &&
	            bind(create, "xrCreateRenderModelEXT") && bind(destroy, "xrDestroyRenderModelEXT") &&
	            bind(user_path, "xrGetRenderModelPoseTopLevelUserPathEXT") &&
	            bind(properties, "xrGetRenderModelPropertiesEXT") &&
	            bind(create_asset, "xrCreateRenderModelAssetEXT") &&
	            bind(destroy_asset, "xrDestroyRenderModelAssetEXT") &&
	            bind(read_asset, "xrGetRenderModelAssetDataEXT") && bind(create_space, "xrCreateRenderModelSpaceEXT");
}

bool
ControllerModels::load(XrSession session, Model &model)
{
	XrRenderModelPropertiesGetInfoEXT property_info{XR_TYPE_RENDER_MODEL_PROPERTIES_GET_INFO_EXT};
	XrRenderModelPropertiesEXT model_properties{XR_TYPE_RENDER_MODEL_PROPERTIES_EXT};
	if (XR_FAILED(properties(model.handle, &property_info, &model_properties))) return false;
	XrRenderModelAssetCreateInfoEXT asset_info{XR_TYPE_RENDER_MODEL_ASSET_CREATE_INFO_EXT};
	asset_info.cacheId = model_properties.cacheId;
	XrRenderModelAssetEXT asset = XR_NULL_HANDLE;
	if (XR_FAILED(create_asset(session, &asset_info, &asset))) return false;
	XrRenderModelAssetDataGetInfoEXT query{XR_TYPE_RENDER_MODEL_ASSET_DATA_GET_INFO_EXT};
	XrRenderModelAssetDataEXT data{XR_TYPE_RENDER_MODEL_ASSET_DATA_EXT};
	std::vector<uint8_t> bytes;
	if (XR_SUCCEEDED(read_asset(asset, &query, &data)) && data.bufferCountOutput > 0 &&
	    data.bufferCountOutput <= max_asset_bytes) {
		bytes.resize(data.bufferCountOutput);
		data.bufferCapacityInput = data.bufferCountOutput;
		data.buffer = bytes.data();
		if (XR_FAILED(read_asset(asset, &query, &data)) || data.bufferCountOutput != bytes.size()) bytes.clear();
	}
	destroy_asset(asset);
	if (bytes.empty()) return false;
	const auto vertices = read_mesh(bytes);
	if (vertices.empty()) return false;
	XrRenderModelSpaceCreateInfoEXT space_info{XR_TYPE_RENDER_MODEL_SPACE_CREATE_INFO_EXT};
	space_info.renderModel = model.handle;
	if (XR_FAILED(create_space(session, &space_info, &model.space))) return false;
	glGenVertexArrays(1, &model.vao);
	glGenBuffers(1, &model.buffer);
	glBindVertexArray(model.vao);
	glBindBuffer(GL_ARRAY_BUFFER, model.buffer);
	glBufferData(GL_ARRAY_BUFFER, vertices.size() * sizeof(Vertex), vertices.data(), GL_STATIC_DRAW);
	glEnableVertexAttribArray(0);
	glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, sizeof(Vertex), reinterpret_cast<void *>(offsetof(Vertex, position)));
	glEnableVertexAttribArray(1);
	glVertexAttribPointer(1, 3, GL_FLOAT, GL_FALSE, sizeof(Vertex), reinterpret_cast<void *>(offsetof(Vertex, color)));
	glBindVertexArray(0);
	glBindBuffer(GL_ARRAY_BUFFER, 0);
	model.vertices = static_cast<GLsizei>(vertices.size());
	__android_log_print(ANDROID_LOG_INFO, tag, "OpenXR controller render model loaded: %zu triangles", vertices.size() / 3);
	return true;
}

void
ControllerModels::discover(XrSession session, const std::array<XrPath, 2> &hands)
{
	uint32_t count = 0;
	XrInteractionRenderModelIdsEnumerateInfoEXT info{XR_TYPE_INTERACTION_RENDER_MODEL_IDS_ENUMERATE_INFO_EXT};
	if (XR_FAILED(enumerate(session, &info, 0, &count, nullptr)) || count > max_model_count) return;
	std::vector<XrRenderModelIdEXT> ids(count);
	if (count != 0 && XR_FAILED(enumerate(session, &info, count, &count, ids.data()))) return;
	ids.resize(count);
	changed = false;
	models.erase(std::remove_if(models.begin(), models.end(), [&](Model &model) {
		if (std::find(ids.begin(), ids.end(), model.id) != ids.end()) return false;
		release(model);
		return true;
	}), models.end());
	for (auto id : ids) {
		if (std::any_of(models.begin(), models.end(), [id](const auto &model) { return model.id == id; })) continue;
		Model model;
		model.id = id;
		XrRenderModelCreateInfoEXT create_info{XR_TYPE_RENDER_MODEL_CREATE_INFO_EXT};
		create_info.renderModelId = id;
		if (XR_FAILED(create(session, &create_info, &model.handle))) continue;
		XrInteractionRenderModelTopLevelUserPathGetInfoEXT path_info{
		    XR_TYPE_INTERACTION_RENDER_MODEL_TOP_LEVEL_USER_PATH_GET_INFO_EXT};
		path_info.topLevelUserPathCount = hands.size();
		path_info.topLevelUserPaths = hands.data();
		XrPath hand = XR_NULL_PATH;
		if (XR_SUCCEEDED(user_path(model.handle, &path_info, &hand)) &&
		    std::find(hands.begin(), hands.end(), hand) != hands.end() &&
		    std::none_of(models.begin(), models.end(), [hand](const auto &m) { return m.hand == hand; }) &&
		    load(session, model)) {
			model.hand = hand;
			models.push_back(model);
		} else {
			release(model);
		}
	}
}

void
ControllerModels::update(XrSession session, XrSpace base, XrTime time, const std::array<XrPath, 2> &hands)
{
	if (!supported) return;
	if (changed) discover(session, hands);
	constexpr XrSpaceLocationFlags tracked = XR_SPACE_LOCATION_POSITION_TRACKED_BIT |
	                                        XR_SPACE_LOCATION_ORIENTATION_TRACKED_BIT;
	for (auto &model : models) {
		XrSpaceLocation location{XR_TYPE_SPACE_LOCATION};
		model.visible = XR_SUCCEEDED(xrLocateSpace(model.space, base, time, &location)) &&
		                (location.locationFlags & tracked) == tracked;
		model.pose = location.pose;
	}
}

void
ControllerModels::draw(GLint position_uniform, GLint orientation_uniform) const
{
	for (const auto &model : models) {
		if (!model.visible) continue;
		const auto &p = model.pose.position;
		const auto &q = model.pose.orientation;
		glUniform3f(position_uniform, p.x, p.y, p.z);
		glUniform4f(orientation_uniform, q.x, q.y, q.z, q.w);
		glBindVertexArray(model.vao);
		glDrawArrays(GL_TRIANGLES, 0, model.vertices);
	}
	glBindVertexArray(0);
}

void
ControllerModels::release(Model &model)
{
	if (model.space != XR_NULL_HANDLE) xrDestroySpace(model.space);
	if (model.handle != XR_NULL_HANDLE) destroy(model.handle);
	if (model.vao != 0) glDeleteVertexArrays(1, &model.vao);
	if (model.buffer != 0) glDeleteBuffers(1, &model.buffer);
}

void
ControllerModels::reset()
{
	for (auto &model : models) release(model);
	models.clear();
}

} // namespace cv10_launcher
