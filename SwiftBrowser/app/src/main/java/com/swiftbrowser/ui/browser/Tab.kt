package com.swiftbrowser.ui.browser

import android.graphics.Bitmap
import android.webkit.WebView

data class Tab(
    val id: Long = System.currentTimeMillis(),
    var webView: WebView? = null,
    var url: String? = null,
    // 从外部打开本地文件时：WebView 实际加载的是缓存副本（loadedLocalUrl），
    // 地址栏应显示用户传入的原始 URI（displayUrl），与 Chrome 的行为一致
    var loadedLocalUrl: String? = null,
    var displayUrl: String? = null,
    var title: String? = null,
    var thumbnail: Bitmap? = null,
    // window.open() 弹窗标签页对应的发起标签页 id：弹窗执行 window.close()
    // （如 OAuth 登录流程结束时）应切回这个标签页，而不是留在已经没用的空白弹窗上
    var openerTabId: Long? = null,
    // 放大字体模式：只针对开启时的当前页面有效，跳转到其它页面自动关闭
    var bigFontModeEnabled: Boolean = false,
    // 开启放大字体模式时所在页面的 URL；导航到其它 URL 时据此关闭模式
    var bigFontPageUrl: String? = null,
    // 放大字体模式上次使用的字号百分比（50–300），关闭再开启、重启 App 后都能恢复
    var bigFontTextZoom: Int = 150,
    // 当前页面是否正以「百度贴吧模式」渲染（桌面版 UA + 桌面视口 + 超大帖子字体）。
    // 只在打开贴吧页面时生效，离开贴吧或关闭贴吧模式后恢复原设置。
    var tiebaModeActive: Boolean = false,
    // 从上次退出前恢复的阅读进度（纵向滚动像素）；页面加载完成后消费一次即清空
    var pendingScrollRestore: Int? = null,
    // 首页被当成一条正常历史记录叠在当前网页之上（在网页中按了首页键）：
    // 此时按后退键应回到这个网页，而不是把首页当作导航起点
    var homeOverWebPage: Boolean = false
)
