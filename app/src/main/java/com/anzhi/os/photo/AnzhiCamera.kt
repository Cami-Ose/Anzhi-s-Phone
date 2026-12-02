package com.anzhi.os.photo

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 她自己按一次快门（PLAN 第四节 `picture` / `map` 两处都要相机）。
 *
 * **不弹预览**：直接从 ImageReader 取一张 JPEG 落盘。她要的是图，不是让人按快门 ——
 * 走 `ACTION_IMAGE_CAPTURE` 的话必须有人在屏幕前按一下，那就不是她的手了。
 *
 * ⚠️ 三条如实失败，不许编：
 * ① 相机被别的 App 占着 → `CAMERA_IN_USE`，明说「现在拍不了」
 * ② 超时没出图 → 返回 null，**不返回一张空文件**
 * ③ 没这张相机（前置/后置缺失）→ 明说是哪一张没有
 *
 * 产出的文件**不经 MediaStore**：这是安知自己拍的，先落私有目录，
 * 要不要进相册由下一步决定（签名那条链会走 `gallery_store`）。
 */
object AnzhiCamera {

    private const val TAG = "AnzhiCamera"

    /** 默认拍多大。6a 后置 12.2MP，取 4:3 的 4032×3024 直出太慢，缩到 1920 宽够用。 */
    const val DEFAULT_WIDTH = 1920
    const val DEFAULT_HEIGHT = 1440

    /** 从 openCamera 到出图的上限。超了就返回 null —— 卡住比拍不到更坏。 */
    private const val TIMEOUT_MS = 6_000L

    /**
     * 拍一张。
     *
     * @param lensFacing `LENS_FACING_BACK` / `LENS_FACING_FRONT`
     * @param outFile 落在哪（父目录不存在会被建出来）
     * @return 成功返回文件本身；失败返回 null，原因写进日志
     */
    fun capture(
        context: Context,
        outFile: File,
        lensFacing: Int = CameraCharacteristics.LENS_FACING_BACK,
    ): File? {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return fail("没有 CAMERA_SERVICE")

        val cameraId = when (val r = pickCamera(manager, lensFacing)) {
            null -> return fail(
                if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) "这台机器没有前置相机"
                else "这台机器没有后置相机"
            )
            else -> r
        }

        outFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val size = pickSize(manager, cameraId)
        val reader = ImageReader.newInstance(size.width, size.height,
            android.graphics.ImageFormat.JPEG, 1)

        val thread = HandlerThread("anzhi-camera").apply { start() }
        val handler = Handler(thread.looper)
        val done = CountDownLatch(1)
        // 跨线程写、主线程读 —— 局部变量没法加 @Volatile，用原子布尔
        val saved = java.util.concurrent.atomic.AtomicBoolean(false)

        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null

        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val buf = image.planes[0].buffer
                // JPEG 是一段连续字节；buffer 的 position/limit 不一定是满的
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                // 空图不落盘：0 字节的文件看着像成功，其实什么也没有
                if (bytes.isNotEmpty()) {
                    outFile.writeBytes(bytes)
                    saved.set(true)
                } else {
                    Log.w(TAG, "取到空图，不落盘")
                }
            } catch (e: Exception) {
                Log.w(TAG, "写图失败: ${e.javaClass.simpleName} ${e.message}")
            } finally {
                image.close()
                done.countDown()
            }
        }, handler)

        try {
            val waiter = CountDownLatch(1)
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    waiter.countDown()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    waiter.countDown()
                    done.countDown()
                }

                // 相机被别人占着走这里 —— 这不是「没实现」，是现在真的拍不了
                override fun onError(camera: CameraDevice, error: Int) {
                    Log.w(TAG, "开相机失败 error=$error" +
                        if (error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE) "（被别的 App 占着）" else "")
                    camera.close()
                    waiter.countDown()
                    done.countDown()
                }
            }, handler)

            if (!waiter.await(3, TimeUnit.SECONDS)) {
                return fail("相机 3 秒没打开（可能被别的 App 占着）")
            }
            val cam = device ?: return fail("相机没打开成功")
            val afMode = autoFocusModeFor(manager, cameraId)

            val ready = CountDownLatch(1)
            cam.createCaptureSession(
                listOf(reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        try {
                            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                            req.addTarget(reader.surface)
                            // 自动对焦 / 自动曝光：不设的话直出可能全黑
                            req.set(CaptureRequest.CONTROL_AF_MODE, afMode)
                            req.set(CaptureRequest.CONTROL_AE_MODE,
                                CaptureRequest.CONTROL_AE_MODE_ON)
                            // 单张而不是 setRepeatingRequest：连拍会一直往只有一个槽的
                            // ImageReader 里怼，第二次就堵住了
                            s.capture(req.build(), null, handler)
                            ready.countDown()
                        } catch (e: Exception) {
                            Log.w(TAG, "起拍失败: ${e.javaClass.simpleName} ${e.message}")
                            ready.countDown()
                            done.countDown()
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        Log.w(TAG, "capture session 配置失败")
                        ready.countDown()
                        done.countDown()
                    }
                },
                handler
            )

            if (!ready.await(2, TimeUnit.SECONDS)) return fail("相机 2 秒没准备好")
            if (!done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) return fail("6 秒没出图")
            return if (saved.get()) {
                Log.i(TAG, "拍好了: ${outFile.name} ${outFile.length()} 字节")
                outFile
            } else {
                fail("拍是拍了，但图没写出来")
            }
        } catch (e: CameraAccessException) {
            // 权限在系统签名下已经在 manifest 里；走到这里多半是相机服务自己出事
            return fail("相机访问异常: ${e.reason} ${e.message}")
        } catch (e: Exception) {
            return fail("拍照异常: ${e.javaClass.simpleName} ${e.message}")
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader.close() }
            thread.quitSafely()
        }
    }

    /**
     * 这台相机支持的对焦模式里挑一个。
     *
     * 固定写 `CONTINUOUS_PICTURE` 有个坑：前置相机、部分固定焦相机不支持它，
     * `setCaptureRequest` 直接抛 `IllegalArgumentException`，整张拍不出来。
     * 所以先查 `CONTROL_AF_AVAILABLE_MODES`，一个都没有就用 OFF。
     */
    private fun autoFocusModeFor(manager: CameraManager, cameraId: String): Int = try {
        val modes: IntArray = manager.getCameraCharacteristics(cameraId)
            .get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        when {
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in modes ->
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            CaptureRequest.CONTROL_AF_MODE_AUTO in modes ->
                CaptureRequest.CONTROL_AF_MODE_AUTO
            else -> CaptureRequest.CONTROL_AF_MODE_OFF
        }
    } catch (e: Exception) {
        Log.w(TAG, "查对焦模式失败，用 OFF: ${e.javaClass.simpleName}")
        CaptureRequest.CONTROL_AF_MODE_OFF
    }

    /** 有没有这张相机 —— 调用方决定要不要拍之前先问。 */
    fun hasCamera(context: Context, lensFacing: Int = CameraCharacteristics.LENS_FACING_BACK): Boolean {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return false
        return pickCamera(manager, lensFacing) != null
    }

    private fun pickCamera(manager: CameraManager, lensFacing: Int): String? = try {
        manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == lensFacing
        }
    } catch (e: Exception) {
        Log.w(TAG, "列相机失败: ${e.javaClass.simpleName} ${e.message}")
        null
    }

    /**
     * 挑一个 JPEG 输出尺寸。
     *
     * 取「宽不超过 [DEFAULT_WIDTH] 里最大的那个」：太小糊，太大慢。
     * 一张都没有就退回常量 —— 不能因为挑不到尺寸就整条拍不了。
     */
    private fun pickSize(manager: CameraManager, cameraId: String): Size = try {
        val map = manager.getCameraCharacteristics(cameraId)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes: Array<Size> = map?.getOutputSizes(android.graphics.ImageFormat.JPEG)
            ?: emptyArray()
        sizes.filter { it.width <= DEFAULT_WIDTH * 2 }
            .maxByOrNull { it.width.toLong() * it.height }
            ?: sizes.minByOrNull { it.width.toLong() * it.height }
            ?: Size(DEFAULT_WIDTH, DEFAULT_HEIGHT)
    } catch (e: Exception) {
        Log.w(TAG, "挑尺寸失败，用默认: ${e.javaClass.simpleName}")
        Size(DEFAULT_WIDTH, DEFAULT_HEIGHT)
    }

    private fun fail(msg: String): File? {
        Log.w(TAG, msg)
        return null
    }
}
