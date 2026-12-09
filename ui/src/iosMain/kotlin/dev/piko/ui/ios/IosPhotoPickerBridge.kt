@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.piko.ui.ios

import platform.UIKit.UIViewController
import kotlin.concurrent.Volatile

/**
 * Swift 相册选择完成回调：返回已拷贝到临时目录的本地文件路径列表与读取失败数。
 */
interface IosPhotoPickCompletion {
    fun onCompleted(filePaths: List<String>, failedCount: Int)
}

/**
 * Swift 侧原生相册选择器委托接口，由 `IosPhotoPicker.swift` 实现并在 `PikoApp.swift` 启动时注册。
 */
interface IosNativePhotoPickerDelegate {
    fun presentPhotoPicker(host: UIViewController, completion: IosPhotoPickCompletion)
}

/**
 * Kotlin 与 Swift 间的原生系统相册选择器注册桥。
 */
object IosPhotoPickerBridge {
    @Volatile
    private var delegate: IosNativePhotoPickerDelegate? = null

    val isAvailable: Boolean get() = delegate != null

    fun registerPicker(picker: IosNativePhotoPickerDelegate) {
        delegate = picker
    }

    internal fun currentDelegate(): IosNativePhotoPickerDelegate? = delegate
}
