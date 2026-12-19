# SPDX-License-Identifier: BSL-1.0

if(XRT_BUILD_CV10_SPATIAL_LAUNCHER)
	find_package(OpenXR CONFIG REQUIRED)
	add_library(cv10-spatial-launcher SHARED cv10_spatial_launcher.cpp cv10_launcher_models.cpp)
	target_compile_features(cv10-spatial-launcher PRIVATE cxx_std_17)
	target_include_directories(cv10-spatial-launcher SYSTEM PRIVATE ${PROJECT_SOURCE_DIR}/src/external/cgltf)
	target_link_libraries(cv10-spatial-launcher PRIVATE xrt-interfaces OpenXR::openxr_loader EGL GLESv3 android dl jnigraphics log mediandk)
endif()

add_library(cv10-kit-slam SHARED cv10_kit_slam.cpp cv10_kit_v4l2.cpp)
target_compile_features(cv10-kit-slam PRIVATE cxx_std_17)
target_compile_options(cv10-kit-slam PRIVATE -O2)
target_link_libraries(cv10-kit-slam PRIVATE dl log)
target_link_options(cv10-kit-slam PRIVATE -Wl,-z,max-page-size=16384)

if(ANDROID AND CV10_SNPE_SDK_ROOT)
	set(SNPE_INCLUDE_DIR "${CV10_SNPE_SDK_ROOT}/include/SNPE")
	set(SNPE_ARM64_DIR "${CV10_SNPE_SDK_ROOT}/lib/aarch64-android")
	if(NOT EXISTS "${SNPE_INCLUDE_DIR}/SNPE/SNPE.hpp" OR NOT EXISTS "${SNPE_ARM64_DIR}/libSNPE.so")
		message(FATAL_ERROR "CV10_SNPE_SDK_ROOT does not contain the Android SNPE headers and arm64 runtime")
	endif()
	add_library(cv10-snpe SHARED IMPORTED GLOBAL)
	set_target_properties(cv10-snpe PROPERTIES IMPORTED_LOCATION "${SNPE_ARM64_DIR}/libSNPE.so")
	add_library(cv10-hiai-compat SHARED cv10_hiai_compat.cpp)
	set_target_properties(cv10-hiai-compat PROPERTIES OUTPUT_NAME hiai)
	target_compile_features(cv10-hiai-compat PRIVATE cxx_std_17)
	# The two image resize loops and SNPE tensor iterators are part of the
	# camera cadence; keep them optimized in debug diagnostic APKs as well.
	target_compile_options(cv10-hiai-compat PRIVATE -O3)
	target_include_directories(cv10-hiai-compat PRIVATE
		${CMAKE_CURRENT_SOURCE_DIR}/hiai_compat/include
		${SNPE_INCLUDE_DIR})
	target_link_libraries(cv10-hiai-compat PRIVATE cv10-snpe dl log)
	target_link_options(cv10-hiai-compat PRIVATE -Wl,-z,max-page-size=16384)
	set(SNPE_REQUIRED_RUNTIME_LIBS libSnpeHtpPrepare.so libSnpeHtpV73Stub.so)
	# SNPE 2.17 ships the HTP backend in libSNPE/libSnpeHtp*, while newer
	# QAIRT releases add QNN runtime libraries and calculator stubs. Copy only
	# the libraries present in the selected SDK so its userspace matches the
	# target's installed HTP skeleton version. Declare them as byproducts so
	# AGP preserves and packages the copied runtime files after CMake regenerates.
	set(SNPE_OPTIONAL_RUNTIME_LIBS
		libSnpeHtpV73CalculatorStub.so libQnnHtpPrepare.so libQnnHtpV73Stub.so
		libQnnHtpV73CalculatorStub.so libQnnHtp.so libQnnSystem.so)
	set(SNPE_RUNTIME_LIBS ${SNPE_REQUIRED_RUNTIME_LIBS} ${SNPE_OPTIONAL_RUNTIME_LIBS})
	foreach(SNPE_RUNTIME_LIB IN LISTS SNPE_RUNTIME_LIBS)
		if(EXISTS "${SNPE_ARM64_DIR}/${SNPE_RUNTIME_LIB}")
			add_custom_command(TARGET cv10-hiai-compat POST_BUILD
				COMMAND ${CMAKE_COMMAND} -E copy_if_different "${SNPE_ARM64_DIR}/${SNPE_RUNTIME_LIB}"
				        "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}/${SNPE_RUNTIME_LIB}"
				BYPRODUCTS "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}/${SNPE_RUNTIME_LIB}")
		elseif(SNPE_RUNTIME_LIB IN_LIST SNPE_REQUIRED_RUNTIME_LIBS)
			message(FATAL_ERROR "SNPE runtime library is missing: ${SNPE_ARM64_DIR}/${SNPE_RUNTIME_LIB}")
		endif()
	endforeach()
endif()

# Original CV10 6DoF locator uses UVC payload reassembly provided by Android-compatible libuvc.
if(ANDROID)
	include(FetchContent)
	FetchContent_Declare(UVCCamera
		GIT_REPOSITORY https://github.com/saki4510t/UVCCamera.git
		GIT_TAG c9399e63dfab4b6d260d8cbef92182abc6de0ee0
		GIT_SHALLOW TRUE)
	FetchContent_Populate(UVCCamera)
	set(UVC_JNI_DIR ${uvccamera_SOURCE_DIR}/libuvccamera/src/main/jni)
	set(UVC_ABI_LIBS ${UVC_JNI_DIR}/libs/${ANDROID_ABI})
	set(NDK_ROOT ${CMAKE_ANDROID_NDK})
	if(NOT NDK_ROOT)
		set(NDK_ROOT $ENV{ANDROID_NDK_HOME})
	endif()
	if(NOT NDK_ROOT)
		set(NDK_ROOT $ENV{ANDROID_NDK_ROOT})
	endif()
	find_program(NDK_BUILD_EXECUTABLE NAMES ndk-build ndk-build.cmd HINTS ${NDK_ROOT} ${NDK_ROOT}/build REQUIRED)
	add_custom_target(UVCCameraNative
		COMMAND ${NDK_BUILD_EXECUTABLE}
			NDK_PROJECT_PATH=${UVC_JNI_DIR}
			APP_BUILD_SCRIPT=Android.mk
			NDK_APPLICATION_MK=Application.mk
			APP_ABI=${ANDROID_ABI}
			APP_PLATFORM=android-26
		WORKING_DIRECTORY ${UVC_JNI_DIR}
		BYPRODUCTS
			${UVC_ABI_LIBS}/libusb100.so
			${UVC_ABI_LIBS}/libuvc.so
			${UVC_ABI_LIBS}/libjpeg-turbo1500.so
		USES_TERMINAL)
	add_library(CV10::usb100 SHARED IMPORTED)
	set_target_properties(CV10::usb100 PROPERTIES IMPORTED_LOCATION ${UVC_ABI_LIBS}/libusb100.so)
	add_library(CV10::uvc SHARED IMPORTED)
	set_target_properties(CV10::uvc PROPERTIES IMPORTED_LOCATION ${UVC_ABI_LIBS}/libuvc.so)
	add_library(CV10::jpeg SHARED IMPORTED)
	set_target_properties(CV10::jpeg PROPERTIES IMPORTED_LOCATION ${UVC_ABI_LIBS}/libjpeg-turbo1500.so)
	add_library(cv10-kit-uvc SHARED cv10_kit_uvc.cpp)
	target_compile_features(cv10-kit-uvc PRIVATE cxx_std_17)
	target_include_directories(cv10-kit-uvc SYSTEM PRIVATE
		${UVC_JNI_DIR}/libuvc/include
		${UVC_JNI_DIR}/libusb
		${UVC_JNI_DIR})
	target_link_libraries(cv10-kit-uvc PRIVATE CV10::uvc CV10::usb100 CV10::jpeg log m)
	target_link_options(cv10-kit-uvc PRIVATE -Wl,-z,max-page-size=16384)
	add_dependencies(cv10-kit-uvc UVCCameraNative)
	# AGP only packages .so files from the target output dir; copy the
	# imported UVCCamera prebuilts next to libcv10-kit-uvc.so so dlopen finds
	# its DT_NEEDED dependencies inside the APK.
	add_custom_command(TARGET cv10-kit-uvc POST_BUILD
		COMMAND ${CMAKE_COMMAND} -E copy_if_different ${UVC_ABI_LIBS}/libuvc.so $<TARGET_FILE_DIR:cv10-kit-uvc>/
		COMMAND ${CMAKE_COMMAND} -E copy_if_different ${UVC_ABI_LIBS}/libusb100.so $<TARGET_FILE_DIR:cv10-kit-uvc>/
		COMMAND ${CMAKE_COMMAND} -E copy_if_different ${UVC_ABI_LIBS}/libjpeg-turbo1500.so $<TARGET_FILE_DIR:cv10-kit-uvc>/)
endif()
