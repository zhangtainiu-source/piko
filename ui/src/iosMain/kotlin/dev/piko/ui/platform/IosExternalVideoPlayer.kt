@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.piko.ui.platform

import dev.piko.shared.i18n.tr
import dev.piko.ui.ios.IosHostBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.Foundation.NSURL
import platform.UIKit.UIAlertAction
import platform.UIKit.UIAlertActionStyleCancel
import platform.UIKit.UIAlertActionStyleDefault
import platform.UIKit.UIAlertController
import platform.UIKit.UIAlertControllerStyleAlert
import platform.UIKit.UIApplication
import platform.UIKit.UIPasteboard
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume

internal enum class IosNonNativeChoice {
    OPEN_PLAYER,
    COPY_LINK,
    TRY_BUILT_IN,
    CANCELLED,
}

private val IOS_EXTERNAL_PLAYERS = listOf("Infuse", "Outplayer", "VLC", "SenPlayer", "nPlayer", "Rex")

/** Use an expiring CDN URL: iOS may suspend Piko as soon as the other player opens. */
internal class IosExternalVideoPlayer : ExternalVideoPlayer {
    override val requiresDirectUrl = true

    override suspend fun open(url: String, fileName: String): Boolean = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { result ->
            val host = IosHostBridge.topViewController()
            if (host == null) {
                result.resume(false)
                return@suspendCancellableCoroutine
            }
            val dialog = UIAlertController.alertControllerWithTitle(
                title = tr("选择播放器", "Choose player", "プレーヤーを選択", "플레이어 선택", "選擇播放器"),
                message = fileName,
                preferredStyle = UIAlertControllerStyleAlert,
            )
            IOS_EXTERNAL_PLAYERS.forEach { player ->
                dialog.addAction(UIAlertAction.actionWithTitle(player, UIAlertActionStyleDefault) {
                    if (!result.isActive) return@actionWithTitle
                    val destination = resolveDestinationUrl(player, url)
                    if (destination == null) {
                        result.resume(false)
                    } else {
                        UIApplication.sharedApplication.openURL(destination, options = emptyMap<Any?, Any>()) { opened ->
                            if (result.isActive) result.resume(opened)
                        }
                    }
                })
            }
            dialog.addAction(UIAlertAction.actionWithTitle(
                tr("复制链接（其他播放器）", "Copy link for another player", "リンクをコピー", "링크 복사", "複製連結（其他播放器）"),
                UIAlertActionStyleDefault,
            ) {
                if (!result.isActive) return@actionWithTitle
                UIPasteboard.generalPasteboard.string = url
                result.resume(true)
            })
            dialog.addAction(UIAlertAction.actionWithTitle(tr("取消", "Cancel", "キャンセル", "취소", "取消"), UIAlertActionStyleCancel) {
                if (result.isActive) result.resume(true)
            })
            result.invokeOnCancellation {
                dispatch_async(dispatch_get_main_queue()) {
                    dialog.dismissViewControllerAnimated(false, completion = null)
                }
            }
            host.presentViewController(dialog, animated = true, completion = null)
        }
    }
}

internal suspend fun launchIosExternalPlayer(player: String, url: String): Boolean = withContext(Dispatchers.Main) {
    val destination = resolveDestinationUrl(player, url) ?: return@withContext false
    suspendCancellableCoroutine { result ->
        UIApplication.sharedApplication.openURL(destination, options = emptyMap<Any?, Any>()) { opened ->
            if (result.isActive) result.resume(opened)
        }
    }
}

internal suspend fun chooseIosNonNativeAction(fileName: String): Pair<IosNonNativeChoice, String?> =
    withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { result ->
            val host = IosHostBridge.topViewController()
            if (host == null) {
                result.resume(IosNonNativeChoice.CANCELLED to null)
                return@suspendCancellableCoroutine
            }
            val dialog = UIAlertController.alertControllerWithTitle(
                title = tr("外部播放器打开", "Open with external player", "外部プレーヤーで開く", "외부 플레이어로 열기", "使用外部播放器開啟"),
                message = tr(
                    "$fileName 可能不被内置播放器支持，推荐直接用外部播放器打开",
                    "$fileName may not be supported by the built-in player. Open it with an external player.",
                    "$fileName は内蔵プレーヤーで再生できない可能性があります。外部プレーヤーで開くことをおすすめします。",
                    "$fileName 은(는) 기본 플레이어에서 지원되지 않을 수 있습니다. 외부 플레이어로 여는 것을 권장합니다.",
                    "$fileName 可能不被內建播放器支援，建議直接使用外部播放器開啟",
                ),
                preferredStyle = UIAlertControllerStyleAlert,
            )
            IOS_EXTERNAL_PLAYERS.forEach { player ->
                dialog.addAction(UIAlertAction.actionWithTitle(player, UIAlertActionStyleDefault) {
                    if (result.isActive) result.resume(IosNonNativeChoice.OPEN_PLAYER to player)
                })
            }
            dialog.addAction(
                UIAlertAction.actionWithTitle(
                    tr("复制链接（其他播放器）", "Copy link for another player", "リンクをコピー", "링크 복사", "複製連結（其他播放器）"),
                    UIAlertActionStyleDefault,
                ) {
                    if (result.isActive) result.resume(IosNonNativeChoice.COPY_LINK to null)
                },
            )
            dialog.addAction(
                UIAlertAction.actionWithTitle(
                    tr("用内置播放器尝试", "Try built-in player", "内蔵プレーヤーで試す", "기본 플레이어로 시도", "使用內建播放器嘗試"),
                    UIAlertActionStyleDefault,
                ) {
                    if (result.isActive) result.resume(IosNonNativeChoice.TRY_BUILT_IN to null)
                },
            )
            dialog.addAction(
                UIAlertAction.actionWithTitle(
                    tr("取消", "Cancel", "キャンセル", "취소", "取消"),
                    UIAlertActionStyleCancel,
                ) {
                    if (result.isActive) result.resume(IosNonNativeChoice.CANCELLED to null)
                },
            )
            result.invokeOnCancellation {
                dispatch_async(dispatch_get_main_queue()) {
                    dialog.dismissViewControllerAnimated(false, completion = null)
                }
            }
            host.presentViewController(dialog, animated = true, completion = null)
        }
    }

private fun resolveDestinationUrl(player: String, url: String): NSURL? {
    val raw = externalPlayerUrl(player, url) ?: return null
    NSURL.URLWithString(raw)?.let { return it }
    val sanitized = escapeInvalidUrlCharacters(raw)
    return NSURL.URLWithString(sanitized)
}

/** 对未转义的空白、非 ASCII 与分隔保留符之外的非法字符做 UTF-8 百分号编码，保留原合法 URI 结构与已有 `%XX`。 */
private fun escapeInvalidUrlCharacters(raw: String): String = buildString(raw.length) {
    val hex = "0123456789ABCDEF"
    raw.encodeToByteArray().forEach { b ->
        val n = b.toInt() and 0xff
        val safeAscii = n in 33..126 &&
            n != 34 && n != 60 && n != 62 &&
            n != 91 && n != 92 && n != 93 && n != 94 &&
            n != 96 && n != 123 && n != 124 && n != 125
        if (safeAscii) {
            append(n.toChar())
        } else {
            append('%')
            append(hex[n shr 4])
            append(hex[n and 15])
        }
    }
}
