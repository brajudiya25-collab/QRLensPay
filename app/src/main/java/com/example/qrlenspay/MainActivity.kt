
private fun discoverCameras() {

    backLenses.clear()
    frontSelector = null

    val provider = cameraProvider ?: return

    for (info in provider.availableCameraInfos) {

        val camera2 = Camera2CameraInfo.from(info)
        val cameraId = camera2.cameraId

        val facing = camera2.getCameraCharacteristic(
            CameraCharacteristics.LENS_FACING
        )

        if (facing == CameraCharacteristics.LENS_FACING_FRONT) {

            if (frontSelector == null) {
                frontSelector = createSelector(
                    cameraId,
                    CameraSelector.LENS_FACING_FRONT
                )
            }
            continue
        }

        if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

        val pixelArray = camera2.getCameraCharacteristic(
            CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE
        ) ?: continue

        val megapixels =
            pixelArray.width.toLong() *
            pixelArray.height.toLong() / 1_000_000.0

        val focal = camera2.getCameraCharacteristic(
            CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
        )?.firstOrNull() ?: continue

        // Only keep approximately 8MP Ultra-wide camera.
        if (megapixels !in 6.5..10.0) continue

        backLenses.add(
            LensOption(
                cameraId = cameraId,
                selector = createSelector(
                    cameraId,
                    CameraSelector.LENS_FACING_BACK
                ),
                megapixels = megapixels,
                focalLength = focal,
                label = "Ultra-wide 8MP"
            )
        )

        Log.d(TAG, "Ultra-wide found: $cameraId")
    }

    currentLensIndex = 0

    if (backLenses.isEmpty()) {
        Toast.makeText(
            this,
            "Ultra-wide camera CameraX mein available nahi hai",
            Toast.LENGTH_LONG
        ).show()
    }
}
