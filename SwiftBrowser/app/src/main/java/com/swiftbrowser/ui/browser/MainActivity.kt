package com.swiftbrowser.ui.browser

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import android.provider.OpenableColumns
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.widget.SeekBar
import android.widget.TextView
import java.io.File
import android.view.ActionMode
import android.view.DragEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.*
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.webkit.ScriptHandler
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.roundToInt
import com.swiftbrowser.R
import com.swiftbrowser.SwiftBrowserApp
import com.swiftbrowser.data.entity.Bookmark
import com.swiftbrowser.data.entity.DownloadRecord
import com.swiftbrowser.download.DownloadService
import com.swiftbrowser.databinding.ActivityMainBinding
import com.swiftbrowser.ui.auth.LoginActivity
import com.swiftbrowser.ui.bookmark.BookmarkActivity
import com.swiftbrowser.ui.history.HistoryActivity
import com.swiftbrowser.ui.speeddial.LiftAction
import com.swiftbrowser.ui.speeddial.SpeedDialAdapter
import com.swiftbrowser.ui.speeddial.SpeedDialDragHelper
import com.swiftbrowser.ui.speeddial.SpeedDialItem
import com.swiftbrowser.util.FaviconProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var speedDialAdapter: SpeedDialAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper
    private var folderItemTouchHelper: ItemTouchHelper? = null

    private val app get() = application as SwiftBrowserApp
    private val bookmarkDao get() = app.database.bookmarkDao()
    private val historyDao get() = app.database.historyDao()
    private val cloudSync get() = app.cloudSyncManager

    // 音量键翻页设置
    // ratio 含义：0.0 = 一行高度（~50dp），1.0 = 整屏高度；线性插值
    private val prefs: SharedPreferences by lazy {
        getSharedPreferences("browser_prefs", Context.MODE_PRIVATE)
    }
    private var volumeScrollEnabled: Boolean
        get() = prefs.getBoolean("volume_scroll_enabled", true)
        set(value) { prefs.edit().putBoolean("volume_scroll_enabled", value).apply() }
    private var volumeScrollRatio: Float
        get() = prefs.getFloat("volume_scroll_ratio", 1.0f)
        set(value) { prefs.edit().putFloat("volume_scroll_ratio", value).apply() }

    // 繁转简
    private var t2sEnabled: Boolean
        get() = prefs.getBoolean("t2s_enabled", false)
        set(value) { prefs.edit().putBoolean("t2s_enabled", value).apply() }
    // 缓存的转换 JS（包含字典）；首次需要时从 assets 加载
    private var t2sScriptCache: String? = null
    // 纯文本文件（txt 等）的版本：不跳过 <pre>，否则正文不会被转换
    private var t2sPlainTextScriptCache: String? = null

    // 桌面模式：使用桌面版 User-Agent 并以宽视口渲染
    private var desktopModeEnabled: Boolean
        get() = prefs.getBoolean("desktop_mode_enabled", false)
        set(value) { prefs.edit().putBoolean("desktop_mode_enabled", value).apply() }

    // 百度贴吧模式：开启后打开贴吧页面自动进入桌面版，并把帖子字体放得特别大，
    // 这样在「概览」（整页缩放到屏宽）下也能直接读帖子。仅作用于贴吧页面。
    private var tiebaModeEnabled: Boolean
        get() = prefs.getBoolean("tieba_mode_enabled", false)
        set(value) { prefs.edit().putBoolean("tieba_mode_enabled", value).apply() }
    // 百度贴吧模式下的帖子字号百分比（贴吧桌面页缩放到屏宽后，需要放大字体才看得清）
    private var tiebaFontZoom: Int
        get() = prefs.getInt("tieba_font_zoom", TIEBA_DEFAULT_TEXT_ZOOM)
            .coerceIn(TIEBA_MIN_TEXT_ZOOM, TIEBA_MAX_TEXT_ZOOM)
        set(value) {
            prefs.edit()
                .putInt("tieba_font_zoom", value.coerceIn(TIEBA_MIN_TEXT_ZOOM, TIEBA_MAX_TEXT_ZOOM))
                .apply()
        }

    // 放大字体模式：只放大字号（不整体缩放画面），依赖网页自适应宽度自动屏内换行，避免横向溢出。
    // 每个标签页独立开关（存于 Tab.bigFontModeEnabled），不做全局统一配置。
    // 上次使用的字号百分比：打开本地文件（file://）默认进入放大字体模式时沿用该比例。
    private var lastBigFontTextZoom: Int
        get() = prefs.getInt("big_font_text_zoom", BIG_FONT_TEXT_ZOOM)
            .coerceIn(MIN_TEXT_ZOOM, MAX_TEXT_ZOOM)
        set(value) {
            prefs.edit()
                .putInt("big_font_text_zoom", value.coerceIn(MIN_TEXT_ZOOM, MAX_TEXT_ZOOM))
                .apply()
        }
    // 系统 WebView 内核的 Chrome 主版本号，用于拼出与真实 Chrome 一致的 User-Agent
    private val chromeMajorVersion: String by lazy {
        Regex("Chrome/(\\d+)")
            .find(WebSettings.getDefaultUserAgent(this))?.groupValues?.get(1) ?: "131"
    }
    // 移动版（默认）User-Agent，用于在桌面/普通模式间切换。
    // 这里直接拼出 Chrome Android 的 reduced UA，而不是在系统 WebView UA 上删 "; wv"——
    // 只删 "; wv" 会残留 "Version/4.0"（WebView 独有）、"Build/xxx"、真实机型和完整版本号，
    // Cloudflare 这类风控一眼就能认出不是真 Chrome，导致 claude.ai 等站点直接返回拦截页。
    // Chrome 110+ 的移动版 UA 已把机型统一写死成 "Android 10; K"、版本号统一成 "x.0.0.0"。
    private val mobileUserAgent: String by lazy {
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/$chromeMajorVersion.0.0.0 Mobile Safari/537.36"
    }
    // 桌面版 User-Agent：与真实 Chrome on Linux 的 UA 完全一致
    private val desktopUserAgent: String by lazy {
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/$chromeMajorVersion.0.0.0 Safari/537.36"
    }
    // 桌面模式下为各 WebView 注册的 document-start 脚本句柄，用于关闭时移除
    private val desktopScripts = HashMap<WebView, ScriptHandler>()
    // 放大字体模式下为各 WebView 注册的重排脚本句柄，用于关闭模式时移除
    private val bigFontScripts = HashMap<WebView, ScriptHandler>()
    // 放大字体模式下为各 WebView 注册的「强制设备宽度 viewport」脚本句柄
    private val bigFontViewportScripts = HashMap<WebView, ScriptHandler>()
    // 百度贴吧模式下为各 WebView 注册的「只放大正文」脚本句柄
    private val tiebaFontScripts = HashMap<WebView, ScriptHandler>()
    // 记录 blob 下载文件名的 document-start 脚本句柄
    private val blobDownloadScripts = HashMap<WebView, ScriptHandler>()
    // 把网页 viewport 宽度强制为桌面宽度的脚本（渲染前注入）
    private val desktopViewportScript: String by lazy {
        """
        (function() {
            var DESIRED = 'width=$DESKTOP_WIDTH_PX';
            function setViewport() {
                // 强制页面里「所有」viewport meta 都用桌面宽度——
                // 浏览器对多个 viewport meta 取最后生效，必须全部覆盖才能压过网站自带的
                // width=device-width（否则会被它压回手机布局）。
                var metas = document.querySelectorAll('meta[name="viewport"]');
                if (metas.length === 0) {
                    var head = document.head || document.getElementsByTagName('head')[0] || document.documentElement;
                    if (!head) return;
                    var m = document.createElement('meta');
                    m.setAttribute('name', 'viewport');
                    m.setAttribute('content', DESIRED);
                    head.appendChild(m);
                    return;
                }
                for (var i = 0; i < metas.length; i++) {
                    if (metas[i].getAttribute('content') !== DESIRED) {
                        metas[i].setAttribute('content', DESIRED);
                    }
                }
            }
            setViewport();
            document.addEventListener('DOMContentLoaded', setViewport);
            window.addEventListener('load', setViewport);
            // GitHub 等 SPA(Turbo) 会在加载后或站内跳转时插入/重置 viewport，
            // 用 MutationObserver 持续纠正。内容已是目标值时不再写入，不会死循环。
            try {
                new MutationObserver(setViewport).observe(
                    document.documentElement, { childList: true, subtree: true }
                );
            } catch (e) {}
        })();
        """.trimIndent()
    }

    // 放大字体模式的重排样式：只做「标准重排」——文字自动换行、长单词/链接断行、
    // 图片/表格/代码块不超出屏宽；不强制改视口宽度以外的布局，尽量保留网站原布局。
    private val bigFontReflowCss: String by lazy {
        """
        /* 页面根容器永远不超过设备宽度；固定 px 宽度的页面靠这一步收缩 */
        html, body {
          width: 100% !important;
          max-width: 100% !important;
          min-width: 0 !important;
          overflow-wrap: break-word !important;
        }
        /* 关键：Word/公众号/老式网页里常见固定 px 宽的容器（width:900px 等），
           textZoom 放大后文字会撑出屏幕。给所有元素加上限，超宽容器会收缩并重新换行。 */
        body * {
          max-width: 100% !important;
          overflow-wrap: break-word !important;
        }
        div, section, article, main, header, footer, nav, aside, center,
        p, ul, ol, dl, li, table, thead, tbody, tr, td, th, form, pre, blockquote {
          min-width: 0 !important;
        }
        img, video, canvas, svg, iframe, embed, object {
          max-width: 100% !important;
        }
        img, video { height: auto !important; }
        pre, code, kbd, samp {
          max-width: 100% !important;
          white-space: pre-wrap !important;
          overflow-wrap: anywhere !important;
          word-break: break-word !important;
        }
        a, td, th {
          overflow-wrap: anywhere !important;
        }
        """.trimIndent()
    }

    // 幂等注入重排样式。document-start 注入时 <head> 可能还不存在，
    // 用 documentElement 兜底，并在 DOMContentLoaded/load 时再次确认。
    // window.top !== window 直接跳过：只作用于主文档，不污染广告/支付/视频 iframe。
    private val bigFontReflowScript: String by lazy {
        val cssLiteral = org.json.JSONObject.quote(bigFontReflowCss)
        """
        (function() {
          if (window.top !== window) return;
          var STYLE_ID = '__swift_big_font_reflow__';
          var CSS = $cssLiteral;
          function ensure() {
            var root = document.head || document.documentElement;
            if (!root) return;
            var el = document.getElementById(STYLE_ID);
            if (!el) {
              el = document.createElement('style');
              el.id = STYLE_ID;
              root.appendChild(el);
            }
            if (el.textContent !== CSS) el.textContent = CSS;
          }
          ensure();
          if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', ensure);
          }
          window.addEventListener('load', ensure);
        })();
        """.trimIndent()
    }

    // 关闭放大字体模式时移除已注入的重排样式
    private val bigFontReflowRemoveScript: String by lazy {
        """
        (function() {
          var el = document.getElementById('__swift_big_font_reflow__');
          if (el && el.parentNode) el.parentNode.removeChild(el);
        })();
        """.trimIndent()
    }

    // ==================== 百度贴吧模式：只放大帖子正文 ====================
    // 不再使用 WebView 的 textZoom（它会把作者、吧名、按钮、侧栏一起放大），
    // 改为在页面内只对「帖子正文容器」里的文字按比例放大：
    //   .pb-content-wrap   贴吧新版（CSR）主帖正文
    //   .d_post_content / .core_reply_content 等  旧版正文
    // 作者、标题、按钮、侧栏都不在匹配范围内，因此保持原样、不会被放大或遮盖。
    // 同时把正文里固定高度/行高的容器改为随文字自动撑高，避免文字压叠。
    private fun tiebaContentFontScript(scale: Double): String {
        return """
        (function() {
          if (window.top !== window) return;
          var SCALE = $scale;
          // 脚本会被重复注入（页面加载完成、调整字号时），只安装一次；
          // 后续注入直接复用已安装的函数，避免叠加多个 MutationObserver。
          if (window.__swiftTiebaFontInstalled__) {
            try { window.__swiftTiebaApplyScale(SCALE); } catch (e) {}
            return;
          }
          window.__swiftTiebaFontInstalled__ = true;
          // 只匹配帖子正文容器：作者、吧名、标题、按钮、侧栏都不在其中
          var SELECTOR = [
            '.pb-content-wrap',
            '.pb-content',
            '.pb-post-content',
            '.pb-comment-content',
            '.pb-reply-content',
            '.pb-floor-content',
            '.pb-feed-item-content',
            '.pb-feed-content',
            '.pb-thread-content',
            '.pb-post-text',
            // 首页信息流里帖子正文就是 span.text（百度 COS 设计体系的通用文本类）
            'span.text',
            // 帖子卡片标题（如 <span data-v-xxx class="title-text">…</span>）
            '.title-text',
            '.feed-item-content',
            '.feed-content',
            '.d_post_content',
            '.j_d_post_content',
            '.core_reply_content',
            '.lzl_content_main',
            '.j_lzl_content',
            '.post-content',
            '.post_content'
          ].join(',');

          function hasOwnText(el) {
            for (var i = 0; i < el.childNodes.length; i++) {
              var n = el.childNodes[i];
              if (n.nodeType === 3 && n.nodeValue && n.nodeValue.trim().length > 0) return true;
            }
            return false;
          }

          function isSkipped(tag) {
            return tag === 'SCRIPT' || tag === 'STYLE' || tag === 'LINK' || tag === 'META' ||
              tag === 'IMG' || tag === 'VIDEO' || tag === 'CANVAS' || tag === 'IFRAME' ||
              tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || tag === 'SVG';
          }

          // 取元素「放大前」的字号。动态插入的元素可能已经继承了被放大后的字号：
          // 若当前字号 == 最近一个已缩放祖先的当前字号，说明是继承来的，原始字号取祖先保存的值，
          // 避免新内容被反复放大。
          function originalFontSize(el) {
            var cs = getComputedStyle(el);
            var fs = parseFloat(cs.fontSize);
            if (!(fs > 0)) return 0;
            for (var p = el.parentElement; p; p = p.parentElement) {
              if (p.__swiftTiebaAppliedFS != null) {
                if (Math.abs(fs - p.__swiftTiebaAppliedFS) < 0.6) return p.__swiftTiebaOrigFS;
                break;
              }
            }
            return fs;
          }

          function applyScale(scale) {
            window.__swiftTiebaScale = scale;
            if (!document.body) return;
            var roots = document.querySelectorAll(SELECTOR);
            var targets = [];
            // 第一遍：记录所有元素的原始字号。必须在改任何内联样式之前完成，
            // 否则子元素读到的会是父元素放大后的字号，导致指数级放大。
            for (var r = 0; r < roots.length; r++) {
              var root = roots[r];
              var all = root.getElementsByTagName('*');
              for (var i = -1; i < all.length; i++) {
                var el = i < 0 ? root : all[i];
                if (isSkipped(el.tagName)) continue;
                if (el !== root && !hasOwnText(el)) continue;
                if (el.__swiftTiebaOrigFS == null) {
                  var fs = originalFontSize(el);
                  if (!(fs > 0)) continue;
                  var cs = getComputedStyle(el);
                  var lh = parseFloat(cs.lineHeight);
                  el.__swiftTiebaOrigFS = fs;
                  el.__swiftTiebaOrigLH = (isFinite(lh) && lh > 0) ? lh : fs * 1.5;
                  el.__swiftTiebaDisplay = cs.display;
                }
                targets.push(el);
              }
            }
            // 第二遍：应用字号与行高（行高同步放大，文字才不会上下压叠）
            for (var t = 0; t < targets.length; t++) {
              var node = targets[t];
              var applied = node.__swiftTiebaOrigFS * scale;
              node.style.setProperty('font-size', applied + 'px', 'important');
              node.style.setProperty('line-height', (node.__swiftTiebaOrigLH * scale) + 'px', 'important');
              // 原页面常用「单行 + 省略号」或 line-clamp 限制标题，放大后必须解除，才能完整换行显示
              node.style.setProperty('white-space', 'normal', 'important');
              node.style.setProperty('text-overflow', 'clip', 'important');
              node.style.setProperty('-webkit-line-clamp', 'unset', 'important');
              node.style.setProperty('overflow', 'visible', 'important');
              node.style.setProperty('height', 'auto', 'important');
              node.style.setProperty('max-height', 'none', 'important');
              node.style.setProperty('overflow-wrap', 'break-word', 'important');
              node.style.setProperty('word-break', 'break-word', 'important');
              if (node.__swiftTiebaDisplay === '-webkit-box' || node.__swiftTiebaDisplay === 'flex') {
                // 旧式多行截断（display:-webkit-box + line-clamp）解除后改回普通块，避免仍被压成一行
                node.style.setProperty('display', 'block', 'important');
              }
              node.__swiftTiebaAppliedFS = applied;
            }
            // 第三遍：固定高度的容器改为自动增高，放大的文字就不会溢出压住下面的内容。
            // 可滚动容器（overflow auto/scroll）保持原样，避免破坏虚拟列表之类的滚动区域。
            function repairBox(box) {
              if (!(box.clientHeight > 0)) return;
              var cs = getComputedStyle(box);
              // 卡片的标题容器也常带单行省略/多行截断，一并解除，让文字完整换行
              if (cs.whiteSpace === 'nowrap' &&
                  (cs.overflow === 'hidden' || cs.textOverflow === 'ellipsis')) {
                box.style.setProperty('white-space', 'normal', 'important');
                box.style.setProperty('text-overflow', 'clip', 'important');
              }
              if (cs.webkitLineClamp && cs.webkitLineClamp !== 'none') {
                box.style.setProperty('-webkit-line-clamp', 'unset', 'important');
                box.style.setProperty('display', 'block', 'important');
              }
              var oy = cs.overflowY;
              if (oy === 'auto' || oy === 'scroll') return;
              if (box.scrollHeight > box.clientHeight + 2) {
                box.style.setProperty('height', 'auto', 'important');
                box.style.setProperty('max-height', 'none', 'important');
              }
            }
            for (var r2 = 0; r2 < roots.length; r2++) {
              var root2 = roots[r2];
              // 正文元素自身和它的祖先（卡片、标题行等）都可能写死高度
              var up = root2;
              for (var d = 0; up && d < 8; d++, up = up.parentElement) repairBox(up);
              // 正文内部的容器
              var all2 = root2.getElementsByTagName('*');
              for (var m = 0; m < all2.length; m++) repairBox(all2[m]);
            }
          }
          window.__swiftTiebaApplyScale = applyScale;
          applyScale(SCALE);

          var pending = false;
          function schedule() {
            if (pending) return;
            pending = true;
            setTimeout(function() {
              pending = false;
              applyScale(window.__swiftTiebaScale || SCALE);
            }, 500);
          }
          function applyNow() { applyScale(window.__swiftTiebaScale || SCALE); }
          if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', applyNow);
          } else {
            applyNow();
          }
          window.addEventListener('load', function() { applyNow(); setTimeout(applyNow, 1000); });
          try {
            new MutationObserver(schedule).observe(document.documentElement, { childList: true, subtree: true });
          } catch (e) {}
        })();
        """.trimIndent()
    }

    // 放大字体模式的视口脚本：把网页 viewport 强制成「设备宽度」。
    // 有些页面（尤其是公文/Word 导出页）会声明比屏幕更宽的视口，或给容器写死 px 宽，
    // 放大字号后文字仍按那个宽度换行，于是右侧被切掉。
    // 注意：动态修改已有 meta 在 Android WebView 上不一定重新布局，所以额外追加一个
    // 自己的 meta 并始终放在 <head> 末尾；追加/移动 meta 会触发 WebView 重新计算视口。
    private val bigFontViewportScript: String by lazy {
        """
        (function() {
          if (window.top !== window) return;
          var DESIRED = 'width=device-width, initial-scale=1.0';
          var MINE = 'data-swift-bigfont-viewport';
          var scheduled = false;

          function ensure() {
            var head = document.head || document.documentElement;
            if (!head) return;
            // 覆盖网页自带的 viewport，避免它把宽度改回去
            var metas = document.querySelectorAll('meta[name="viewport"]');
            for (var i = 0; i < metas.length; i++) {
              if (metas[i].hasAttribute(MINE)) continue;
              if (!metas[i].hasAttribute('data-swift-bigfont-orig')) {
                metas[i].setAttribute('data-swift-bigfont-orig', metas[i].getAttribute('content') || '');
              }
              if (metas[i].getAttribute('content') !== DESIRED) {
                metas[i].setAttribute('content', DESIRED);
              }
            }
            var mine = document.querySelector('meta[' + MINE + ']');
            if (!mine) {
              mine = document.createElement('meta');
              mine.setAttribute('name', 'viewport');
              mine.setAttribute(MINE, '1');
              mine.setAttribute('content', DESIRED);
            } else if (mine.getAttribute('content') !== DESIRED) {
              mine.setAttribute('content', DESIRED);
            }
            if (mine.parentNode !== head || mine !== head.lastElementChild) {
              head.appendChild(mine);
            }
          }

          function scheduleEnsure() {
            if (scheduled) return;
            scheduled = true;
            setTimeout(function() { scheduled = false; ensure(); }, 100);
          }

          ensure();
          if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', ensure);
          }
          window.addEventListener('load', ensure);
          // SPA 可能动态重置 viewport；只监听 <head> 的直接子节点，开销很小
          try {
            if (document.head) {
              new MutationObserver(scheduleEnsure).observe(document.head, { childList: true });
            }
          } catch (e) {}
        })();
        """.trimIndent()
    }

    // 关闭放大字体模式时恢复网页原本的 viewport
    private val bigFontViewportRestoreScript: String by lazy {
        """
        (function() {
          var metas = document.querySelectorAll('meta[name="viewport"]');
          for (var i = 0; i < metas.length; i++) {
            var m = metas[i];
            if (m.hasAttribute('data-swift-bigfont-viewport')) {
              if (m.parentNode) m.parentNode.removeChild(m);
            } else if (m.hasAttribute('data-swift-bigfont-orig')) {
              var orig = m.getAttribute('data-swift-bigfont-orig');
              if (orig === null || orig === '') {
                m.removeAttribute('content');
              } else {
                m.setAttribute('content', orig);
              }
              m.removeAttribute('data-swift-bigfont-orig');
            }
          }
        })();
        """.trimIndent()
    }

    // 「音量键翻页」注入脚本：让页面自己滚。
    // Why: webView.scrollBy 只能滚 WebView 自身（主文档），而很多页面是
    // html/body{overflow:hidden} + 内部 div 在滚，主文档没有滚动区间，scrollBy 会静默失效。
    // 这里改成沿视口中心处的元素祖先链找「真正在滚」的容器再滚它。
    // 返回 1=已滚动；0=找到了可滚动容器但该方向已到尽头；-1=完全找不到可滚动容器。
    // 占位符 __DY__ 每次按键替换成带符号的位移（CSS px，正数向下滚）。
    private val volumeScrollScript: String by lazy {
        """
        (function() {
            var dy = __DY__;
            var down = dy > 0;
            var foundScroller = false;

            function canScroll(el, win) {
                if (!el || el.nodeType !== 1) return false;
                if (el.scrollHeight - el.clientHeight <= 1) return false;
                // 主文档滚动元素（html/body）默认 overflow:visible 也能滚，不能按 overflow 过滤
                if (el === win.document.scrollingElement) return true;
                var oy = win.getComputedStyle(el).overflowY;
                return oy === 'auto' || oy === 'scroll' || oy === 'overlay';
            }

            // 该方向上还有没有滚动余量。
            // 用余量判断而不是比较赋值前后的 scrollTop：容器若设了 scroll-behavior:smooth，
            // scrollTop 赋值后不会立刻变化，会被误判成「没滚动」。
            function hasRoom(el, win) {
                return down ? (el.scrollTop + el.clientHeight < el.scrollHeight - 1)
                            : (el.scrollTop > 0);
            }

            // 向上取父节点，穿透 Shadow DOM（父节点为空时跳到宿主元素）
            function up(el) {
                if (el.parentElement) return el.parentElement;
                var root = el.getRootNode && el.getRootNode();
                return root && root.host ? root.host : null;
            }

            function scrollIt(el) {
                foundScroller = true;
                el.scrollTop = el.scrollTop + dy;
                return true;
            }

            // 从命中元素沿祖先链往上找最内层的可滚动容器（与真实滚轮的滚动链一致）
            function tryChain(node, win) {
                for (var el = node; el; el = up(el)) {
                    if (!canScroll(el, win)) continue;
                    foundScroller = true;
                    if (hasRoom(el, win)) return scrollIt(el);
                }
                return false;
            }

            function tryDoc(win) {
                var se = win.document.scrollingElement || win.document.documentElement;
                if (!canScroll(se, win)) return false;
                foundScroller = true;
                if (!hasRoom(se, win)) return false;
                win.scrollBy(0, dy);
                return true;
            }

            function scrollInWindow(win) {
                var doc = win.document;
                if (!doc || !doc.body) return false;
                var cx = win.innerWidth / 2, cy = win.innerHeight / 2;
                // 用 elementsFromPoint 而不是 elementFromPoint：固定定位的广告/头部挡住中心点时，
                // 还能拿到它下面的元素继续找滚动容器
                var stack = doc.elementsFromPoint ? doc.elementsFromPoint(cx, cy) : null;
                if (!stack) {
                    var one = doc.elementFromPoint(cx, cy);
                    stack = one ? [one] : [];
                }
                for (var i = 0; i < stack.length && i < 4; i++) {
                    if (tryChain(stack[i], win)) return true;
                }
                if (tryDoc(win)) return true;
                // 中心点落在同源 iframe 里：递归进去滚（跨域 iframe 读不到 document，交给原生兜底）
                var frames = doc.querySelectorAll('iframe, frame');
                for (var j = 0; j < frames.length; j++) {
                    var r = frames[j].getBoundingClientRect();
                    if (r.width < 1 || r.height < 1) continue;
                    if (cx < r.left || cx > r.right || cy < r.top || cy > r.bottom) continue;
                    try {
                        var fw = frames[j].contentWindow;
                        if (fw && fw.document && scrollInWindow(fw)) return true;
                    } catch (e) {}
                }
                return false;
            }

            // 兜底：中心附近没找到滚动容器时，扫一遍常见容器，滚可见面积最大的那个
            function scanWindow(win) {
                var els = win.document.querySelectorAll('div,main,section,article,aside,ul,ol,table,form,body');
                var best = null, bestArea = 0;
                for (var i = 0; i < els.length; i++) {
                    var el = els[i];
                    if (el.clientHeight < 80 || !canScroll(el, win) || !hasRoom(el, win)) continue;
                    var area = el.clientWidth * el.clientHeight;
                    if (area > bestArea) { bestArea = area; best = el; }
                }
                return best ? scrollIt(best) : false;
            }

            if (scrollInWindow(window)) return 1;
            if (!foundScroller && scanWindow(window)) return 1;
            return foundScroller ? 0 : -1;
        })()
        """.trimIndent()
    }

    companion object {
        private const val MENU_ID_YOUDAO = 0x59440001
        private const val MENU_ID_GOOGLE_SEARCH = 0x59440002
        private const val YOUDAO_PACKAGE = "com.youdao.dict"
        // 桌面模式下强制的页面布局宽度（CSS px），用于命中网站的桌面版断点。
        // 取 1024 是为了越过常见桌面断点（如 GitHub/Primer 的 lg=1012px），
        // 否则视口虽变宽但仍落在「平板/窄版」区间，显示不出完整桌面布局。
        private const val DESKTOP_WIDTH_PX = 1024
        // 放大字体模式下的字号缩放比例（只放大字体，不整体缩放画面，网页会自动屏内换行）
        private const val BIG_FONT_TEXT_ZOOM = 150
        // 放大字体模式下双指捏合调节字号的上下限
        private const val MIN_TEXT_ZOOM = 50
        private const val MAX_TEXT_ZOOM = 300
        // 百度贴吧模式的默认帖子字号、可调范围与每次 +/− 的步进
        private const val TIEBA_DEFAULT_TEXT_ZOOM = 250
        private const val TIEBA_MIN_TEXT_ZOOM = 100
        private const val TIEBA_MAX_TEXT_ZOOM = 500
        private const val TIEBA_FONT_ZOOM_STEP = 20
    }

    // ==================== 多标签 ====================
    private val tabs = mutableListOf<Tab>()
    private var activeTab: Tab? = null
    private var isShowingWebView = false
    private var isReordering = false
    private var isToolbarHidden = false
    private var isToolbarAnimating = false
    private lateinit var tabAdapter: TabAdapter

    // 全屏视频
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var originalOrientation: Int = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

    // 贴吧页面里 window.open()/target=_blank 要改到当前标签打开：
    // 用一个临时 WebView 接收弹窗、探测出目标 URL 后再在当前标签加载
    private var tiebaPopupProbe: WebView? = null

    // 当前标签的快捷访问
    private val currentUrl: String? get() = activeTab?.url
    private val currentTitle: String? get() = activeTab?.title

    // 下载
    private var pendingDownload: PendingDownload? = null
    private data class PendingDownload(val url: String, val contentDisposition: String?, val mimeType: String?, val fileName: String)

    // 已在内存里拿到内容（blob:/data:）的下载，等待权限确认后再写入
    private var pendingBytesDownload: PendingBytesDownload? = null
    private data class PendingBytesDownload(val bytes: ByteArray, val fileName: String, val mimeType: String)

    // blob URL 下载：JS 页面把内容读成 base64 后经 DownloadBridge 回传，用 id 关联请求
    private var blobRequestSeq = 0
    private val pendingBlobDownloads = HashMap<String, PendingBlobDownload>()
    private data class PendingBlobDownload(val fallbackName: String, val mimeType: String?)

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            pendingDownload?.let { startDownload(it.url, it.contentDisposition, it.mimeType, it.fileName) }
            pendingBytesDownload?.let { saveBytesToDownloads(it.bytes, it.fileName, it.mimeType) }
        } else {
            Toast.makeText(this, R.string.download_need_permission, Toast.LENGTH_SHORT).show()
        }
        pendingDownload = null
        pendingBytesDownload = null
    }

    // WebView 文件选择（<input type="file">）
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = fileChooserCallback ?: return@registerForActivityResult
        val uris: Array<Uri>? = if (result.resultCode == RESULT_OK) {
            val data = result.data
            val clipData = data?.clipData
            when {
                clipData != null -> Array(clipData.itemCount) { i -> clipData.getItemAt(i).uri }
                data?.data != null -> arrayOf(data.data!!)
                else -> null
            }
        } else null
        callback.onReceiveValue(uris)
        fileChooserCallback = null
    }

    // 保存为 MHTML：先存到临时文件，再让用户选择保存位置后写入
    private var pendingMhtmlTempFile: java.io.File? = null
    private val saveMhtmlLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val temp = pendingMhtmlTempFile
        pendingMhtmlTempFile = null
        if (result.resultCode == RESULT_OK && temp != null) {
            val uri = result.data?.data
            if (uri != null) {
                try {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        temp.inputStream().use { it.copyTo(out) }
                    }
                    Toast.makeText(this, "已保存为 MHTML", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this, "保存失败: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
        temp?.delete()
    }

    // 打开本地文件：复制到缓存目录后用 WebView 加载
    private val openMhtmlLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            result.data?.data?.let { openLocalUri(it) }
        }
    }

    override fun attachBaseContext(newBase: android.content.Context?) {
        val config = android.content.res.Configuration(newBase?.resources?.configuration)
        config.fontScale = 1.0f
        super.attachBaseContext(newBase?.createConfigurationContext(config))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupSpeedDial()
        setupUrlBar()
        setupBottomBar()
        setupMenuButton()
        setupTiebaFontBar()
        setupTabManager()
        setupFindInPage()
        setupKeyboardListener()

        startBrowsing()
    }

    private fun startBrowsing() {
        // 恢复上次退出前的所有标签；没有可恢复的状态时（如首次启动）新建一个标签
        if (!restoreTabsState()) {
            createNewTab()
        }
        handleIntent(intent)
    }

    override fun onStop() {
        super.onStop()
        // 尽早持久化标签状态：进程可能在 onStop 之后被系统直接杀死，不会走到 onDestroy。
        saveTabsState()
    }

    override fun onDestroy() {
        super.onDestroy()
        tiebaPopupProbe?.let { probe ->
            tiebaPopupProbe = null
            try { probe.destroy() } catch (_: Exception) { }
        }
        for (tab in tabs) {
            tab.webView?.let { webView ->
                bigFontScripts.remove(webView)?.remove()
                bigFontViewportScripts.remove(webView)?.remove()
                tiebaFontScripts.remove(webView)?.remove()
                desktopScripts.remove(webView)?.remove()
                blobDownloadScripts.remove(webView)?.remove()
                webView.destroy()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        val uri = intent.data ?: return
        when (uri.scheme) {
            "file", "content" -> openLocalUri(uri)
            else -> loadUrl(uri.toString())
        }
    }

    // ==================== 多标签管理 ====================

    private fun createNewTab(pendingUrl: String? = null): Tab {
        Log.d("OAuthDebug", "createNewTab called pendingUrl=$pendingUrl")
        val tab = Tab()
        tab.webView = createWebView()
        // 预先写入目标 URL，避免 switchToTab() 因 tab.url 为空而先闪一下首页
        tab.url = pendingUrl
        tabs.add(tab)
        switchToTab(tab)
        updateTabCount()
        return tab
    }

    private fun switchToTab(tab: Tab) {
        // 保存当前标签的截图
        captureCurrentTabThumbnail()

        activeTab = tab
        updateTabCount()

        // 切换 WebView 显示
        binding.webViewContainer.removeAllViews()
        tab.webView?.let { binding.webViewContainer.addView(it) }

        // 阅读进度条状态属于具体标签，切换后先重置，再用新标签当前滚动位置重新同步
        // （切换后 WebView 高度可能要等下一次布局才能取到，post 一帧再读取）
        binding.scrollProgressBar.reset()
        tab.webView?.let { wv -> wv.post { if (activeTab == tab) updateScrollProgressBar(wv) } }

        // 标签面板打开时只切换底层内容，不关闭面板
        if (binding.tabOverlay.visibility == View.VISIBLE) {
            binding.etUrl.setText(shownUrl(tab) ?: "")
            isShowingWebView = tab.url != null && !tab.homeOverWebPage
            return
        }

        // 更新地址栏；标签停在首页（首页作为历史记录）时切回来仍显示首页
        if (tab.url != null && !tab.homeOverWebPage) {
            binding.etUrl.setText(shownUrl(tab))
            showWebView()
        } else {
            showHomePage(fromWebPage = tab.homeOverWebPage)
        }
    }

    private fun closeTab(tab: Tab) {
        val isTabOverlayVisible = binding.tabOverlay.visibility == View.VISIBLE

        if (tabs.size <= 1) {
            // 最后一个标签，不关闭，而是清空
            tab.webView?.loadUrl("about:blank")
            tab.url = null
            tab.title = null
            tab.thumbnail = null
            if (!isTabOverlayVisible) {
                showHomePage()
            }
            return
        }

        val index = tabs.indexOf(tab)
        tabs.remove(tab)
        binding.webViewContainer.removeView(tab.webView)
        tab.webView?.let { desktopScripts.remove(it) }
        tab.webView?.let { bigFontScripts.remove(it)?.remove() }
        tab.webView?.let { bigFontViewportScripts.remove(it)?.remove() }
        tab.webView?.let { tiebaFontScripts.remove(it)?.remove() }
        tab.webView?.let { blobDownloadScripts.remove(it)?.remove() }
        tab.webView?.destroy()

        if (tab == activeTab) {
            // 切换到相邻标签
            val newIndex = if (index >= tabs.size) tabs.size - 1 else index
            switchToTab(tabs[newIndex])
        }

        updateTabCount()
    }

    private fun captureCurrentTabThumbnail() {
        val webView = activeTab?.webView ?: return
        if (webView.width > 0 && webView.height > 0) {
            try {
                // 按原始分辨率的一半截图，保持清晰
                val scale = 0.5f
                val w = (webView.width * scale).toInt()
                val h = (webView.height * scale).toInt()
                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                canvas.scale(scale, scale)
                webView.draw(canvas)
                activeTab?.thumbnail = bitmap
            } catch (_: Exception) { }
        }
    }

    private fun updateTabCount() {
        val current = tabs.indexOf(activeTab) + 1
        binding.tvTabCountBottom.text = if (current > 0) "$current/${tabs.size}" else tabs.size.toString()
    }

    // ==================== 标签状态持久化（关闭 App 后恢复上次所有标签） ====================

    /** 把当前所有标签的 URL、标题及阅读进度（滚动位置）存入 SharedPreferences */
    private fun saveTabsState() {
        try {
            val arr = org.json.JSONArray()
            for (tab in tabs) {
                val obj = org.json.JSONObject()
                obj.put("url", tab.url ?: org.json.JSONObject.NULL)
                obj.put("displayUrl", tab.displayUrl ?: org.json.JSONObject.NULL)
                obj.put("loadedLocalUrl", tab.loadedLocalUrl ?: org.json.JSONObject.NULL)
                obj.put("title", tab.title ?: org.json.JSONObject.NULL)
                obj.put("scrollY", tab.webView?.scrollY ?: 0)
                obj.put("bigFontMode", tab.bigFontModeEnabled)
                if (tab.bigFontPageUrl != null) obj.put("bigFontPageUrl", tab.bigFontPageUrl)
                obj.put("textZoom", tab.webView?.settings?.textZoom ?: tab.bigFontTextZoom)
                arr.put(obj)
            }
            prefs.edit()
                .putString("saved_tabs", arr.toString())
                .putInt("saved_active_tab_index", tabs.indexOf(activeTab))
                .apply()
        } catch (_: Exception) { }
    }

    /** 从 SharedPreferences 恢复上次退出前的所有标签；成功恢复至少一个标签时返回 true */
    private fun restoreTabsState(): Boolean {
        val json = prefs.getString("saved_tabs", null) ?: return false
        return try {
            val arr = org.json.JSONArray(json)
            if (arr.length() == 0) return false
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val url = if (obj.isNull("url")) null else obj.optString("url").takeIf { it.isNotEmpty() }
                val displayUrl = if (obj.isNull("displayUrl")) null else obj.optString("displayUrl").takeIf { it.isNotEmpty() }
                val loadedLocalUrl = if (obj.isNull("loadedLocalUrl")) null else obj.optString("loadedLocalUrl").takeIf { it.isNotEmpty() }
                val title = if (obj.isNull("title")) null else obj.optString("title").takeIf { it.isNotEmpty() }
                val scrollY = obj.optInt("scrollY", 0)
                val tab = Tab()
                tab.webView = createWebView()
                tab.url = url
                tab.displayUrl = displayUrl
                tab.loadedLocalUrl = loadedLocalUrl
                tab.title = title
                if (scrollY > 0) tab.pendingScrollRestore = scrollY
                // 恢复放大字体模式（必须在 loadUrl 之前应用，document-start 脚本才能命中首次加载）
                tab.bigFontModeEnabled = obj.optBoolean("bigFontMode", false)
                tab.bigFontPageUrl = if (obj.isNull("bigFontPageUrl")) url
                    else obj.optString("bigFontPageUrl").takeIf { it.isNotEmpty() }
                tab.bigFontTextZoom = obj.optInt("textZoom", BIG_FONT_TEXT_ZOOM)
                    .coerceIn(MIN_TEXT_ZOOM, MAX_TEXT_ZOOM)
                // 本地文件（file://）默认使用放大字体模式，并沿用上次的字号比例
                if (url != null && url.startsWith("file:") && !tab.bigFontModeEnabled) {
                    tab.bigFontModeEnabled = true
                    tab.bigFontPageUrl = url
                    tab.bigFontTextZoom = lastBigFontTextZoom
                } else if (tab.bigFontModeEnabled) {
                    lastBigFontTextZoom = tab.bigFontTextZoom
                }
                if (tab.bigFontModeEnabled) {
                    tab.webView?.let { applyBigFontMode(it, true, tab.bigFontTextZoom) }
                }
                tabs.add(tab)
                if (url != null) {
                    tab.webView?.let { webView ->
                        applyTiebaModeForUrl(webView, url)
                        webView.loadUrl(url)
                    }
                }
            }
            val activeIndex = prefs.getInt("saved_active_tab_index", 0).coerceIn(0, tabs.size - 1)
            switchToTab(tabs[activeIndex])
            updateTabCount()
            true
        } catch (_: Exception) {
            false
        }
    }

    // ==================== 标签管理界面 ====================

    private fun setupTabManager() {
        tabAdapter = TabAdapter(
            onClickTab = { tab ->
                hideTabOverlay()
                switchToTab(tab)
            },
            onCloseTab = { tab ->
                closeTab(tab)
                tabAdapter.activeTabId = activeTab?.id ?: -1L
                tabAdapter.submitList(tabs.toList())
                updateTabCount()
            }
        )

        binding.rvTabs.apply {
            layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = tabAdapter
            PagerSnapHelper().attachToRecyclerView(this)
        }

        // 上滑删除标签
        val swipeCallback = object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.UP) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean = false

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val position = viewHolder.bindingAdapterPosition
                if (position >= 0 && position < tabs.size) {
                    val tab = tabs[position]
                    closeTab(tab)
                    tabAdapter.activeTabId = activeTab?.id ?: -1L
                    tabAdapter.submitList(tabs.toList())
                    updateTabCount()
                }
            }

            override fun getSwipeThreshold(viewHolder: RecyclerView.ViewHolder): Float {
                return 0.15f
            }

            override fun getSwipeEscapeVelocity(defaultValue: Float): Float {
                return defaultValue * 0.5f
            }
        }
        ItemTouchHelper(swipeCallback).attachToRecyclerView(binding.rvTabs)

        binding.btnNewTab.setOnClickListener {
            hideTabOverlay()
            createNewTab()
        }

    }

    private fun toggleTabOverlay() {
        if (binding.tabOverlay.visibility == View.VISIBLE) {
            hideTabOverlay()
        } else {
            showTabOverlay()
        }
    }

    private fun showTabOverlay() {
        captureCurrentTabThumbnail()
        tabAdapter.activeTabId = activeTab?.id ?: -1L
        tabAdapter.submitList(tabs.toList())
        binding.tabOverlay.visibility = View.VISIBLE
        // 滚动到当前标签
        val activeIndex = tabs.indexOfFirst { it.id == activeTab?.id }
        if (activeIndex >= 0) {
            binding.rvTabs.scrollToPosition(activeIndex)
        }
    }

    private fun hideTabOverlay() {
        binding.tabOverlay.visibility = View.GONE
    }

    // ==================== WebView 创建 ====================

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        return SelectionWebView(this).apply {
            // 允许第三方 Cookie（Google 登录需要跨域 Cookie）
            val cookieManager = android.webkit.CookieManager.getInstance()
            cookieManager.setAcceptThirdPartyCookies(this, true)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.displayZoomControls = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.mediaPlaybackRequiresUserGesture = false
            settings.databaseEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            // 允许加载本地文件（用于打开 MHTML 离线网页）
            settings.allowFileAccess = true
            // 允许 JS 弹出新窗口，并支持多窗口——否则 window.open()（如 Google 登录弹窗）
            // 不会触发下面的 onCreateWindow，弹窗请求会被 WebView 直接丢弃
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(true)
            // 缩放模式：放大字体模式下关闭原生画面缩放，改由 SelectionWebView 接管双指手势调节字号。
            // 新标签页默认关闭，与其他标签页的开关状态互相独立。
            applyBigFontMode(this, false)

            // 伪装成普通浏览器，避免 Google 拒绝 WebView 中的 OAuth 登录
            // 同时根据当前是否为桌面模式设置 User-Agent
            applyDesktopMode(this, desktopModeEnabled)

            // 暗黑模式：让网页内容也跟随系统暗色主题
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, true)
            }

            // 原生剪贴板桥接：WebView 默认拒绝 navigator.clipboard.writeText（异步剪贴板 API），
            // 导致 Claude 等网站的"复制代码"按钮点击无效。通过此桥接把写剪贴板交给原生处理。
            addJavascriptInterface(ClipboardBridge(), "AndroidClipboard")
            // blob URL 下载桥接：页面把内存里的 Blob 读成 base64 后交给原生保存
            addJavascriptInterface(DownloadBridge(), "AndroidDownload")
            registerBlobDownloadNameScript(this)

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    Log.d("OAuthDebug", "onPageStarted url=$url view=${view?.hashCode()}")
                    // 放大字体模式只针对当前页面：发生整页导航到其它 URL 时自动关闭
                    if (view != null) clearBigFontModeIfLeavingPage(view, url)
                    // 百度贴吧模式：在页面开始加载时根据目标 URL 切换桌面/普通渲染。
                    // 导航前的 loadUrl / shouldOverrideUrlLoading 已经预先切换过 UA；
                    // 这里再兜底一次（服务器重定向等场景），保证贴吧页一定走桌面配置。
                    if (view != null) applyTiebaModeForUrl(view, url)
                    // 桌面模式视口注入的回退路径：设备不支持 DOCUMENT_START_SCRIPT 时，
                    // 在页面开始加载时尽早注入（可能有轻微闪烁，但能命中桌面布局）。
                    if (view != null && isDesktopRenderingActive(view) &&
                        !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                        view.evaluateJavascript(desktopViewportScript, null)
                    }
                    // blob 下载文件名记录脚本的回退注入
                    if (view != null &&
                        !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                        view.evaluateJavascript(blobDownloadNameScript, null)
                    }
                    // 放大字体模式重排样式的回退路径：设备不支持 DOCUMENT_START_SCRIPT 时，
                    // 在页面开始加载时尽早注入（脚本会在 DOMContentLoaded 前后自行重试）。
                    if (view != null && findTabByWebView(view)?.let {
                            it.bigFontModeEnabled || it.tiebaModeActive
                        } == true && !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                        view.evaluateJavascript(bigFontReflowScript, null)
                        if (!isDesktopRenderingActive(view)) {
                            view.evaluateJavascript(bigFontViewportScript, null)
                        }
                    }
                    val tab = findTabByWebView(view) ?: return
                    tab.url = url
                    // 跳转到非本地页面后不再显示原始 URI（file:// 加载的是缓存副本）
                    if (url != null && url != "about:blank" && !url.startsWith("file:")) {
                        tab.loadedLocalUrl = null
                        tab.displayUrl = null
                    }
                    if (tab == activeTab) {
                        binding.etUrl.setText(shownUrl(tab))
                        binding.progressBar.visibility = View.VISIBLE
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val tab = findTabByWebView(view) ?: return
                    tab.url = url
                    tab.title = view?.title
                    // 跳转到非本地页面后不再显示原始 URI（file:// 加载的是缓存副本）
                    if (url != null && url != "about:blank" && !url.startsWith("file:")) {
                        tab.loadedLocalUrl = null
                        tab.displayUrl = null
                    }
                    if (tab == activeTab) {
                        binding.etUrl.setText(shownUrl(tab))
                        binding.progressBar.visibility = View.GONE
                    }
                    // 放大字体模式：页面加载完成后再次确保重排样式和「设备宽度视口」已生效。
                    // 脚本幂等，重复执行不会累积节点；也能兜住 SPA 重置 viewport 的情况。
                    if (!tab.tiebaModeActive && tab.bigFontModeEnabled && view != null) {
                        view.evaluateJavascript(bigFontReflowScript, null)
                        if (!isDesktopRenderingActive(view)) {
                            view.evaluateJavascript(bigFontViewportScript, null)
                        }
                    }
                    // 百度贴吧模式：页面加载完成后再次强制桌面视口 + 注入大字体重排样式。
                    // 即使 UA 因导航时序没赶在本页请求前生效，这一步也能把页面拉回桌面布局。
                    if (tab.tiebaModeActive && view != null) {
                        view.evaluateJavascript(desktopViewportScript, null)
                        view.evaluateJavascript(bigFontReflowScript, null)
                        // 不支持 document-start 的设备靠这里补注入；支持时也只是用当前字号重新应用一次
                        view.evaluateJavascript(tiebaContentFontScript(tiebaFontZoom / 100.0), null)
                    }
                    // 恢复上次退出前保存的阅读进度（仅消费一次，避免后续跳转/刷新被误恢复）
                    tab.pendingScrollRestore?.let { restoreY ->
                        tab.pendingScrollRestore = null
                        // 延迟一小段时间再滚动：onPageFinished 触发时长文档可能还未完成排版，
                        // 立即 scrollTo 会因为内容高度不够而被钳制回顶部
                        view?.postDelayed({ view.scrollTo(0, restoreY) }, 150)
                    }
                    // 记录历史
                    if (url != null && url != "about:blank") {
                        lifecycleScope.launch {
                            historyDao.insert(
                                com.swiftbrowser.data.entity.History(
                                    title = view?.title ?: url,
                                    url = url
                                )
                            )
                        }
                    }
                    // 繁转简（如已开启）
                    if (t2sEnabled && view != null) {
                        applyT2S(view)
                    }
                    // 注入广告清理脚本：移除广告覆盖层，阻止广告点击劫持
                    view?.evaluateJavascript("""
                        (function() {
                            // 移除透明覆盖层（广告用来劫持点击的）
                            var overlays = document.querySelectorAll('div[style*="z-index"][style*="position"]');
                            overlays.forEach(function(el) {
                                var style = window.getComputedStyle(el);
                                if ((style.opacity === '0' || style.opacity < 0.1 || style.background === 'transparent' || style.backgroundColor === 'transparent')
                                    && parseInt(style.zIndex) > 100
                                    && (style.position === 'fixed' || style.position === 'absolute')
                                    && el.offsetWidth > window.innerWidth * 0.5) {
                                    el.remove();
                                }
                            });
                            // 移除广告 iframe
                            var iframes = document.querySelectorAll('iframe');
                            iframes.forEach(function(iframe) {
                                var src = iframe.src || '';
                                if (src.match(/(magsrv|exoclick|juicyads|trafficjunky|xxxvjmp|mavrtracktor|popads|clickadu)/i)) {
                                    iframe.remove();
                                }
                            });
                        })();
                    """.trimIndent(), null)

                    // 注入剪贴板兼容脚本：把 navigator.clipboard.writeText 与
                    // document.execCommand('copy') 重定向到原生剪贴板，修复 WebView 中
                    // "复制代码"按钮无效的问题。
                    view?.evaluateJavascript("""
                        (function() {
                            if (!window.AndroidClipboard) return;
                            function nativeCopy(text) {
                                try { window.AndroidClipboard.copyToClipboard(String(text)); return true; }
                                catch (e) { return false; }
                            }
                            // 覆盖异步剪贴板 API
                            try {
                                var clip = navigator.clipboard || {};
                                clip.writeText = function(text) {
                                    return nativeCopy(text) ? Promise.resolve() : Promise.reject(new Error('copy failed'));
                                };
                                try { Object.defineProperty(navigator, 'clipboard', { value: clip, configurable: true }); }
                                catch (e) { navigator.clipboard = clip; }
                            } catch (e) {}
                            // 兼容旧的 execCommand('copy')：复制当前选区内容
                            var _exec = document.execCommand ? document.execCommand.bind(document) : null;
                            document.execCommand = function(cmd) {
                                if (cmd && cmd.toLowerCase() === 'copy') {
                                    var sel = window.getSelection ? String(window.getSelection()) : '';
                                    if (sel) { nativeCopy(sel); return true; }
                                }
                                return _exec ? _exec.apply(document, arguments) : false;
                            };
                        })();
                    """.trimIndent(), null)
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val url = request?.url?.toString() ?: return false
                    Log.d("OAuthDebug", "main shouldOverrideUrlLoading url=$url")
                    if (!url.startsWith("http://") && !url.startsWith("https://")) {
                        try {
                            if (url.startsWith("intent://")) {
                                // 解析 intent:// 协议（YouTube 等应用使用此方式打开原生 App）
                                val intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                                try {
                                    startActivity(intent)
                                } catch (_: android.content.ActivityNotFoundException) {
                                    // App 未安装，尝试跳转到应用商店
                                    val packageName = intent.`package`
                                    if (packageName != null) {
                                        startActivity(Intent(Intent.ACTION_VIEW,
                                            Uri.parse("market://details?id=$packageName")))
                                    }
                                }
                            } else {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            }
                        } catch (_: Exception) { }
                        return true
                    }
                    // 拦截广告域名的页面跳转
                    val host = request.url?.host?.lowercase() ?: return false
                    if (isAdHost(host)) {
                        return true // 阻止跳转到广告页面
                    }
                    // 点击链接跳到其它页面时，先关闭当前页面的放大字体模式，
                    // 避免新页面在请求/渲染阶段沿用放大的字号
                    if (view != null && request?.isForMainFrame == true) {
                        clearBigFontModeIfLeavingPage(view, url)
                    }
                    // 点击链接跳转到贴吧（或其他站点）时，在请求真正发出前切换好
                    // 贴吧模式的桌面 UA / 视口，否则这次加载会先拿到手机版页面。
                    if (view != null) applyTiebaModeForUrl(view, url)
                    return false
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val host = request?.url?.host?.lowercase() ?: return null
                    if (isAdHost(host)) {
                        return WebResourceResponse("text/plain", "utf-8", null)
                    }
                    return null
                }

            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (findTabByWebView(view) == activeTab) {
                        binding.progressBar.progress = newProgress
                        if (newProgress == 100) {
                            binding.progressBar.visibility = View.GONE
                        }
                    }
                }

                // 网页调用 window.close()（如 OAuth 弹窗登录结束后）：关闭这个弹窗标签页，
                // 切回发起它的标签页，而不是把这个已经没用的空白页留在屏幕上
                override fun onCloseWindow(window: WebView?) {
                    Log.d("OAuthDebug", "onCloseWindow called")
                    val tab = findTabByWebView(window) ?: return
                    val openerTab = tab.openerTabId?.let { openerId -> tabs.find { it.id == openerId } }
                    closeTab(tab)
                    if (openerTab != null && tabs.contains(openerTab)) {
                        switchToTab(openerTab)
                    }
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    val tab = findTabByWebView(view) ?: return
                    tab.title = title
                }

                // 视频全屏播放
                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (customView != null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    customView = view
                    customViewCallback = callback
                    originalOrientation = requestedOrientation

                    // 隐藏主界面，显示全屏视频
                    binding.mainContent.visibility = View.GONE
                    binding.customViewContainer.visibility = View.VISIBLE
                    binding.customViewContainer.addView(view)

                    window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
                    window.decorView.systemUiVisibility = (
                        View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    )

                    // 根据视频实际宽高比决定方向：横屏视频自动旋转横屏，竖屏视频保持竖屏。
                    // Why: 对竖屏视频强制 SENSOR_LANDSCAPE 会让网站的 fullscreenchange 逻辑
                    // 主动退出全屏（"转一下就恢复"），因此先按视频宽高判断。
                    val webView = activeTab?.webView
                    if (webView != null) {
                        webView.evaluateJavascript(
                            "(function(){var vs=document.querySelectorAll('video');" +
                            "for(var i=0;i<vs.length;i++){var v=vs[i];" +
                            "if(v.videoWidth>0&&v.videoHeight>0)return v.videoWidth+','+v.videoHeight;}" +
                            "return '';})();"
                        ) { result ->
                            val cleaned = result?.removePrefix("\"")?.removeSuffix("\"") ?: ""
                            val parts = cleaned.split(",")
                            val w = parts.getOrNull(0)?.toIntOrNull() ?: 0
                            val h = parts.getOrNull(1)?.toIntOrNull() ?: 0
                            requestedOrientation = when {
                                w > 0 && h > 0 && h > w -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                                else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            }
                        }
                    } else {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    }
                }

                override fun onHideCustomView() {
                    if (customView == null) return

                    // 移除全屏视频，恢复主界面
                    binding.customViewContainer.removeView(customView)
                    binding.customViewContainer.visibility = View.GONE
                    binding.mainContent.visibility = View.VISIBLE

                    customViewCallback?.onCustomViewHidden()
                    customView = null
                    customViewCallback = null

                    // 恢复方向和状态栏
                    requestedOrientation = originalOrientation
                    window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
                    window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
                }

                // 处理 <input type="file"> 的文件选择
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    // 取消之前未完成的回调
                    fileChooserCallback?.onReceiveValue(null)
                    fileChooserCallback = filePathCallback

                    // 不用 fileChooserParams.createIntent()——它会把网页 accept 属性写进 Intent，
                    // 导致系统选择器按 MIME 过滤（如 .srt 这种 MimeTypeMap 没注册的扩展名会被置灰）。
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                    }
                    return try {
                        fileChooserLauncher.launch(intent)
                        true
                    } catch (e: Exception) {
                        fileChooserCallback = null
                        Toast.makeText(this@MainActivity, R.string.file_chooser_unavailable, Toast.LENGTH_SHORT).show()
                        false
                    }
                }

                // 处理 OAuth 等需要弹窗的页面（如 Google 登录）
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: android.os.Message?
                ): Boolean {
                    Log.d("OAuthDebug", "onCreateWindow fired, isDialog=$isDialog isUserGesture=$isUserGesture")
                    // 贴吧页面（tieba.baidu.com 任意页面）里通过 target=_blank / window.open()
                    // 打开的链接，一律在当前标签里加载，不再新建标签。
                    val openerTab = findTabByWebView(view)
                    val openerUrl = view?.url ?: openerTab?.url
                    if (isTiebaUrl(openerUrl)) {
                        if (openPopupInCurrentTab(openerTab, resultMsg)) return true
                    }
                    // 直接把 window.open() 弹窗放进一个新标签页，复用完整配置的 WebView 实例。
                    // 之前用一次性临时 WebView 探测目标 URL、再销毁重建到另一个 WebView 里的做法，
                    // 会丢失 window.open() 返回给网页 JS 的窗口引用，导致 Google 登录流程最后一步
                    // window.opener.postMessage() 回传失败——网页检测不到弹窗完成后会再弹一次，
                    // 表现为又跳出一个空白新标签页，而真正登录成功的内容停留在前一个标签页里。
                    // 广告弹窗拦截交给这个新 WebView 自身 webViewClient 里已有的 isAdHost 判断。
                    val tab = Tab()
                    tab.openerTabId = activeTab?.id
                    val popupWebView = createWebView()
                    tab.webView = popupWebView
                    tabs.add(tab)
                    switchToTab(tab)
                    updateTabCount()
                    // 弹窗内容即将异步加载，tab.url 目前还是 null，switchToTab 会先显示首页——
                    // 这里直接切到 WebView 视图，避免卡在首页看不到弹窗加载出来的内容
                    showWebView()
                    val transport = resultMsg?.obj as? WebView.WebViewTransport
                    transport?.webView = popupWebView
                    resultMsg?.sendToTarget()
                    return true
                }
            }

            // 通过触摸事件检测滑动方向，隐藏/显示工具栏
            // 这样即使页面内部 div 滚动（如 SPA 应用）也能检测到
            var touchStartY = 0f
            var lastTouchY = 0f
            var totalDy = 0f
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        touchStartY = event.y
                        lastTouchY = event.y
                        totalDy = 0f
                    }
                    MotionEvent.ACTION_MOVE -> {
                        // 工具栏动画期间 WebView 的高度/位置在变，event.y 会跳变；
                        // 跳过累加并同步基准点，避免反馈循环导致屏幕抖动
                        if (isToolbarAnimating) {
                            lastTouchY = event.y
                            totalDy = 0f
                        } else {
                            val dy = lastTouchY - event.y // 正值=手指上滑=页面下滚
                            totalDy += dy
                            lastTouchY = event.y
                            if (findTabByWebView(this) == activeTab && isShowingWebView) {
                                if (totalDy > 30 && !isToolbarHidden) {
                                    hideToolbar()
                                    totalDy = 0f
                                } else if (totalDy < -30 && isToolbarHidden) {
                                    showToolbar()
                                    totalDy = 0f
                                }
                            }
                        }
                    }
                }
                false // 不消费事件，让 WebView 正常处理触摸
            }

            // 下载监听
            setDownloadListener { url, _userAgent, contentDisposition, mimeType, _contentLength ->
                when {
                    // blob: 是页面内存里的数据，DownloadService 用 HTTP 请求不了，
                    // 必须让页面 JS 把内容读成 base64 交给原生保存
                    url.startsWith("blob:") -> startBlobDownload(this, url, contentDisposition, mimeType)
                    url.startsWith("data:") -> startDataUriDownload(url, contentDisposition)
                    else -> {
                        val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                        showDownloadConfirmDialog(url, contentDisposition, mimeType, fileName)
                    }
                }
            }

            // 长按图片：弹出"下载图片"菜单
            setOnLongClickListener { v ->
                val webView = v as? WebView ?: return@setOnLongClickListener false
                val result = webView.hitTestResult
                val type = result.type
                if (type == WebView.HitTestResult.IMAGE_TYPE ||
                    type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
                    val imageUrl = result.extra
                    if (!imageUrl.isNullOrBlank()) {
                        showImageLongPressMenu(imageUrl)
                        return@setOnLongClickListener true
                    }
                }
                false
            }

        }
    }

    /**
     * 把贴吧页面里 target=_blank / window.open() 打开的链接加载到当前标签。
     * onCreateWindow 本身拿不到目标 URL，所以先交给一个临时 WebView 接收弹窗请求，
     * 在它开始导航时读出 URL，再用发起请求的标签加载，最后销毁临时 WebView。
     */
    private fun openPopupInCurrentTab(openerTab: Tab?, resultMsg: android.os.Message?): Boolean {
        val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
        val targetTab = openerTab ?: activeTab ?: return false
        val probe = WebView(this)
        probe.settings.javaScriptEnabled = true
        tiebaPopupProbe = probe
        var handled = false

        fun finishWith(url: String?) {
            if (handled) return
            // about:blank 是弹窗的初始空页，继续等真正的目标地址
            if (url.isNullOrEmpty() || url == "about:blank") return
            handled = true
            if (tiebaPopupProbe === probe) tiebaPopupProbe = null
            probe.stopLoading()
            probe.post { try { probe.destroy() } catch (_: Exception) { } }

            if (url.startsWith("http://") || url.startsWith("https://")) {
                // 与普通导航一致：广告域名直接丢弃
                val host = try { Uri.parse(url).host?.lowercase() } catch (_: Exception) { null }
                if (host != null && isAdHost(host)) return
                // 在当前标签打开；发起页不是激活标签时先切回去
                if (activeTab != targetTab) switchToTab(targetTab) else showWebView()
                targetTab.webView?.let { webView ->
                    clearBigFontModeIfLeavingPage(webView, url)
                    applyTiebaModeForUrl(webView, url)
                    webView.loadUrl(url)
                }
            } else if (!url.startsWith("javascript:", ignoreCase = true)) {
                // 非 http 链接（intent://、应用商店等）交给系统处理
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (_: Exception) { }
            }
        }

        probe.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                finishWith(request?.url?.toString())
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                finishWith(url)
            }
        }

        transport.webView = probe
        resultMsg.sendToTarget()

        // 兜底：window.open() 后临时 WebView 若一直没导航，4 秒后回收，避免泄漏
        probe.postDelayed({
            if (!handled && tiebaPopupProbe === probe) {
                tiebaPopupProbe = null
                try { probe.destroy() } catch (_: Exception) { }
            }
        }, 4000)
        return true
    }

    // ==================== 长按图片下载 ====================

    private fun showImageLongPressMenu(imageUrl: String) {
        AlertDialog.Builder(this)
            .setItems(arrayOf(getString(R.string.download_image))) { _, _ ->
                downloadImage(imageUrl)
            }
            .show()
    }

    private fun downloadImage(imageUrl: String) {
        if (imageUrl.startsWith("data:")) {
            // base64 内联图片，DownloadManager 无法处理，直接解码保存
            saveDataUriImage(imageUrl)
            return
        }
        // http/https 图片走统一的下载流程（含权限处理）
        val fileName = URLUtil.guessFileName(imageUrl, null, null)
        requestDownload(imageUrl, null, null, fileName)
    }

    // 保存 data:URI 形式的内联图片到下载目录
    private fun saveDataUriImage(dataUri: String) {
        try {
            val commaIndex = dataUri.indexOf(',')
            if (commaIndex < 0) throw IllegalArgumentException("invalid data uri")
            val header = dataUri.substring(5, commaIndex) // 去掉开头的 "data:"
            val mimeType = header.substringBefore(';').ifBlank { "image/*" }
            val isBase64 = header.contains("base64")
            val dataPart = dataUri.substring(commaIndex + 1)
            val bytes = if (isBase64) {
                android.util.Base64.decode(dataPart, android.util.Base64.DEFAULT)
            } else {
                Uri.decode(dataPart).toByteArray()
            }

            val ext = when {
                mimeType.contains("png") -> "png"
                mimeType.contains("gif") -> "gif"
                mimeType.contains("webp") -> "webp"
                mimeType.contains("jpeg") || mimeType.contains("jpg") -> "jpg"
                else -> "img"
            }
            val fileName = getUniqueFileName("image_${System.currentTimeMillis()}.$ext")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(android.provider.MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                ) ?: throw IllegalStateException("insert failed")
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            } else {
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                File(downloadsDir, fileName).outputStream().use { it.write(bytes) }
            }
            Toast.makeText(this, getString(R.string.image_saved, fileName), Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, R.string.image_save_failed, Toast.LENGTH_SHORT).show()
        }
    }

    // 网页 JS 调用的原生剪贴板桥接，配合注入脚本修复"复制代码"按钮
    private inner class ClipboardBridge {
        @android.webkit.JavascriptInterface
        fun copyToClipboard(text: String) {
            runOnUiThread {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("text", text))
            }
        }
    }

    // 继承 WebView 以定制文字选择菜单：把"有道翻译"挪到"复制"紧后面
    private inner class SelectionWebView(context: Context) : WebView(context) {
        // 放大字体模式下接管双指捏合手势：只调节 textZoom（字号），不整体缩放画面，
        // 网页靠自适应宽度和注入的重排样式自动屏内换行（原生画面缩放已在 applyBigFontMode 关闭）。
        // ScaleGestureDetector.scaleFactor 是「相对上一帧」的增量，必须用浮点累加，
        // 不能每帧乘手势起点的固定值，否则字号几乎不动。
        private var pinchAccumulatedZoom = 100f
        private var lastAppliedTextZoom = 100
        private val fontZoomDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    pinchAccumulatedZoom = settings.textZoom.toFloat()
                    lastAppliedTextZoom = settings.textZoom
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val factor = detector.scaleFactor
                    if (!factor.isFinite() || factor <= 0f) return true
                    pinchAccumulatedZoom = (pinchAccumulatedZoom * factor)
                        .coerceIn(MIN_TEXT_ZOOM.toFloat(), MAX_TEXT_ZOOM.toFloat())
                    val target = pinchAccumulatedZoom.roundToInt()
                    // 每 2% 才写一次，减少复杂页面逐帧重排的卡顿
                    if (abs(target - lastAppliedTextZoom) >= 2) {
                        lastAppliedTextZoom = target
                        settings.textZoom = target
                        updateBigFontTextZoom(this@SelectionWebView, target)
                    }
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    // 收尾时把不足 2% 的零头也落到位
                    val target = pinchAccumulatedZoom.roundToInt()
                        .coerceIn(MIN_TEXT_ZOOM, MAX_TEXT_ZOOM)
                    if (target != settings.textZoom) {
                        settings.textZoom = target
                    }
                    lastAppliedTextZoom = target
                    updateBigFontTextZoom(this@SelectionWebView, target)
                }
            }
        )

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (findTabByWebView(this)?.bigFontModeEnabled == true) {
                fontZoomDetector.onTouchEvent(event)
            }
            return super.onTouchEvent(event)
        }

        override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
            super.onScrollChanged(l, t, oldl, oldt)
            if (findTabByWebView(this) == activeTab) {
                updateScrollProgressBar(this)
            }
        }

        override fun startActionMode(callback: ActionMode.Callback?): ActionMode? =
            super.startActionMode(wrapCallback(callback))

        override fun startActionMode(callback: ActionMode.Callback?, type: Int): ActionMode? =
            super.startActionMode(wrapCallback(callback), type)

        // 用 Callback2 包装：文字选择是浮动工具栏(TYPE_FLOATING)，
        // 必须转发 onGetContentRect 才能浮在选中文字旁，否则会退化成屏幕底部的栏
        private fun wrapCallback(callback: ActionMode.Callback?): ActionMode.Callback =
            object : ActionMode.Callback2() {
                override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean =
                    callback?.onCreateActionMode(mode, menu) ?: true

                override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?): Boolean {
                    // 先让 WebView 填充默认项（含异步加入的 PROCESS_TEXT 项）
                    callback?.onPrepareActionMode(mode, menu)
                    if (menu != null) customizeMenu(menu)
                    return true
                }

                override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?): Boolean {
                    if (item?.itemId == MENU_ID_YOUDAO) {
                        evaluateJavascript("(function(){return window.getSelection().toString();})();") { value ->
                            val word = decodeJsString(value)
                            if (word.isNotBlank()) openYoudaoDict(word)
                        }
                        mode?.finish()
                        return true
                    }
                    if (item?.itemId == MENU_ID_GOOGLE_SEARCH) {
                        evaluateJavascript("(function(){return window.getSelection().toString();})();") { value ->
                            val word = decodeJsString(value)
                            if (word.isNotBlank()) searchOnGoogle(word)
                        }
                        mode?.finish()
                        return true
                    }
                    return callback?.onActionItemClicked(mode, item) ?: false
                }

                override fun onDestroyActionMode(mode: ActionMode?) {
                    callback?.onDestroyActionMode(mode)
                }

                override fun onGetContentRect(mode: ActionMode?, view: View?, outRect: Rect?) {
                    val cb2 = callback as? ActionMode.Callback2
                    if (cb2 != null) {
                        cb2.onGetContentRect(mode, view, outRect)
                    } else {
                        super.onGetContentRect(mode, view, outRect)
                    }
                }
            }

        // 移除系统自动加到末尾的有道项，并在"复制"后面插入自定义的"有道翻译"
        private fun customizeMenu(menu: Menu) {
            // 1. 移除 WebView 自动添加的有道 PROCESS_TEXT 项（避免重复）
            for (i in menu.size() - 1 downTo 0) {
                val item = menu.getItem(i)
                if (item.itemId == MENU_ID_YOUDAO) continue
                val pkg = item.intent?.`package` ?: item.intent?.component?.packageName
                val isYoudao = pkg == YOUDAO_PACKAGE || (item.title?.contains("有道") == true)
                if (isYoudao) menu.removeItem(item.itemId)
            }
            // 2. 在"复制"紧后面插入自定义项（order 与复制相同，后插入即排在其后）
            val copyTitle = getString(android.R.string.copy)
            var order = 2 // 复制的默认 order
            for (i in 0 until menu.size()) {
                if (menu.getItem(i).title?.toString() == copyTitle) {
                    order = menu.getItem(i).order
                    break
                }
            }
            if (menu.findItem(MENU_ID_YOUDAO) == null) {
                menu.add(0, MENU_ID_YOUDAO, order, "有道翻译")
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            }
            if (menu.findItem(MENU_ID_GOOGLE_SEARCH) == null) {
                menu.add(0, MENU_ID_GOOGLE_SEARCH, order, "谷歌搜索")
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            }
        }
    }

    // evaluateJavascript 返回的是 JSON 编码的字符串，解码为原始文本
    private fun decodeJsString(value: String?): String {
        if (value == null || value == "null") return ""
        return try {
            org.json.JSONArray("[$value]").getString(0)
        } catch (_: Exception) {
            value.trim('"')
        }
    }

    // 调用有道词典 App 查询选中的文字（标准 PROCESS_TEXT 划词机制）
    private fun openYoudaoDict(word: String) {
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_PROCESS_TEXT, word.trim())
            putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
            setPackage(YOUDAO_PACKAGE)
        }
        try {
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, "未安装有道词典 App", Toast.LENGTH_SHORT).show()
            try {
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("market://details?id=$YOUDAO_PACKAGE")))
            } catch (_: android.content.ActivityNotFoundException) { }
        }
    }

    // 在新标签页中用谷歌搜索选中的文字
    private fun searchOnGoogle(word: String) {
        val url = "https://www.google.com/search?q=" + Uri.encode(word.trim())
        val tab = createNewTab(url)
        tab.webView?.loadUrl(url)
    }

    // ==================== 下载 ====================

    private fun showDownloadConfirmDialog(url: String, contentDisposition: String?, mimeType: String?, fileName: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.download_confirm)
            .setMessage(getString(R.string.download_confirm_message, fileName))
            .setPositiveButton(R.string.save) { _, _ ->
                requestDownload(url, contentDisposition, mimeType, fileName)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ==================== 内存数据下载（blob: / data:） ====================
    // 不少网页用 Blob + URL.createObjectURL + <a download> 导出文件（如 LRC 导出）。
    // WebView 的 DownloadListener 只会收到一个 blob: URL，DownloadService 用
    // HttpURLConnection 请求不了这种协议，只能由页面 JS 把内容读出来交给原生保存。

    /**
     * 记录 <a download href="blob:..."> 的文件名。
     * DownloadListener 拿不到 download 属性，所以预先在页面里把 blob URL → 文件名记下来。
     */
    private val blobDownloadNameScript: String
        get() = """
            (function() {
                if (window.__swiftBlobDownloadNames) return;
                window.__swiftBlobDownloadNames = {};
                function record(a) {
                    try {
                        var href = a.href || '';
                        var name = a.getAttribute('download');
                        if (href.indexOf('blob:') === 0 && name) {
                            window.__swiftBlobDownloadNames[href] = name;
                        }
                    } catch (e) {}
                }
                var originalClick = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function() {
                    if (this.hasAttribute && this.hasAttribute('download')) record(this);
                    return originalClick.apply(this, arguments);
                };
                document.addEventListener('click', function(e) {
                    try {
                        var a = e.target && e.target.closest ? e.target.closest('a[download]') : null;
                        if (a) record(a);
                    } catch (e) {}
                }, true);
            })();
        """.trimIndent()

    private fun registerBlobDownloadNameScript(webView: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        if (blobDownloadScripts.containsKey(webView)) return
        blobDownloadScripts[webView] =
            WebViewCompat.addDocumentStartJavaScript(webView, blobDownloadNameScript, setOf("*"))
    }

    // 网页 JS 调用的原生下载桥接
    private inner class DownloadBridge {
        @JavascriptInterface
        fun onBlobDownloaded(id: String, fileName: String, mimeType: String, base64: String?) {
            runOnUiThread { handleBlobDownloaded(id, fileName, mimeType, base64) }
        }
    }

    private fun startBlobDownload(webView: WebView, blobUrl: String, contentDisposition: String?, mimeType: String?) {
        val fallbackName = URLUtil.guessFileName(blobUrl, contentDisposition, mimeType)
        val id = (++blobRequestSeq).toString()
        pendingBlobDownloads[id] = PendingBlobDownload(fallbackName, mimeType)
        val js = """
            (function() {
                var id = ${org.json.JSONObject.quote(id)};
                var url = ${org.json.JSONObject.quote(blobUrl)};
                function fail() {
                    try { AndroidDownload.onBlobDownloaded(id, '', '', null); } catch (e) {}
                }
                try {
                    fetch(url).then(function(r) { return r.blob(); }).then(function(blob) {
                        var reader = new FileReader();
                        reader.onload = function() {
                            try {
                                var data = String(reader.result || '');
                                var comma = data.indexOf(',');
                                var names = window.__swiftBlobDownloadNames || {};
                                var name = names[url] || '';
                                AndroidDownload.onBlobDownloaded(
                                    id, name, blob.type || '',
                                    comma >= 0 ? data.slice(comma + 1) : ''
                                );
                            } catch (e) { fail(); }
                        };
                        reader.onerror = fail;
                        reader.readAsDataURL(blob);
                    }).catch(fail);
                } catch (e) { fail(); }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun handleBlobDownloaded(id: String, jsFileName: String, jsMimeType: String, base64: String?) {
        val pending = pendingBlobDownloads.remove(id) ?: return
        if (base64 == null) {
            Toast.makeText(this, getString(R.string.download_failed, "读取文件内容失败"), Toast.LENGTH_SHORT).show()
            return
        }
        val bytes = try {
            android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
        } catch (_: Exception) {
            null
        }
        if (bytes == null) {
            Toast.makeText(this, getString(R.string.download_failed, "数据解码失败"), Toast.LENGTH_SHORT).show()
            return
        }
        val fileName = sanitizeDownloadFileName(jsFileName).ifBlank { pending.fallbackName }
        val mimeType = jsMimeType.ifBlank { pending.mimeType.orEmpty() }
            .ifBlank { MimeTypeMap.getSingleton().getMimeTypeFromExtension(fileExtension(fileName)) ?: "application/octet-stream" }
        showInMemoryDownloadConfirmDialog(bytes, fileName, mimeType)
    }

    private fun startDataUriDownload(dataUri: String, contentDisposition: String?) {
        val commaIndex = dataUri.indexOf(',')
        if (commaIndex < 0) return
        val header = dataUri.substring(5, commaIndex)
        val mimeType = header.substringBefore(';').ifBlank { "application/octet-stream" }
        val dataPart = dataUri.substring(commaIndex + 1)
        val bytes = try {
            if (header.contains("base64")) {
                android.util.Base64.decode(dataPart, android.util.Base64.DEFAULT)
            } else {
                Uri.decode(dataPart).toByteArray()
            }
        } catch (_: Exception) {
            null
        }
        if (bytes == null) {
            Toast.makeText(this, getString(R.string.download_failed, "数据解码失败"), Toast.LENGTH_SHORT).show()
            return
        }
        // 不能把整个 data URI 传给 guessFileName（可能非常大），只借用它解析 contentDisposition 里的文件名
        val fallbackName = URLUtil.guessFileName("data:", contentDisposition, mimeType)
            .ifBlank { "download." + (MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: "bin") }
        val fileName = sanitizeDownloadFileName(fallbackName)
        showInMemoryDownloadConfirmDialog(bytes, fileName, mimeType)
    }

    private fun showInMemoryDownloadConfirmDialog(bytes: ByteArray, fileName: String, mimeType: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.download_confirm)
            .setMessage(getString(R.string.download_confirm_message, fileName))
            .setPositiveButton(R.string.save) { _, _ ->
                requestSaveBytes(bytes, fileName, mimeType)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun requestSaveBytes(bytes: ByteArray, fileName: String, mimeType: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
                pendingBytesDownload = PendingBytesDownload(bytes, fileName, mimeType)
                storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }
        saveBytesToDownloads(bytes, fileName, mimeType)
    }

    private fun saveBytesToDownloads(bytes: ByteArray, rawFileName: String, mimeType: String) {
        lifecycleScope.launch {
            var finalName: String? = null
            var error: String? = null
            withContext(Dispatchers.IO) {
                try {
                    val name = uniqueDownloadFileName(rawFileName)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = android.content.ContentValues().apply {
                            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                            put(android.provider.MediaStore.Downloads.MIME_TYPE, mimeType)
                            put(android.provider.MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                            put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
                        }
                        val uri = contentResolver.insert(
                            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                        ) ?: throw IllegalStateException("无法在下载目录创建文件")
                        try {
                            val out = contentResolver.openOutputStream(uri)
                                ?: throw IllegalStateException("无法写入下载目录")
                            out.use { it.write(bytes) }
                        } catch (e: Exception) {
                            try { contentResolver.delete(uri, null, null) } catch (_: Exception) { }
                            throw e
                        }
                        contentResolver.update(uri, android.content.ContentValues().apply {
                            put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                        }, null, null)
                    } else {
                        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                        dir.mkdirs()
                        File(dir, name).outputStream().use { it.write(bytes) }
                    }
                    finalName = name
                } catch (e: Exception) {
                    error = e.message ?: e.javaClass.simpleName
                }
            }
            val savedName = finalName
            if (savedName != null) {
                try {
                    app.database.downloadRecordDao().insert(
                        DownloadRecord(fileName = savedName, url = "blob:", mimeType = mimeType)
                    )
                } catch (_: Exception) { }
                Toast.makeText(this@MainActivity, getString(R.string.download_complete, savedName), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity, getString(R.string.download_failed, error ?: "未知错误"), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun sanitizeDownloadFileName(name: String): String {
        val cleaned = name.substringAfterLast('/').substringAfterLast('\\')
            .filter { it >= ' ' && it != '\u007f' }
            .trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "" else cleaned
    }

    private fun fileExtension(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0 && dot < fileName.length - 1) fileName.substring(dot + 1).lowercase() else ""
    }

    private fun uniqueDownloadFileName(raw: String): String {
        val fileName = sanitizeDownloadFileName(raw).ifBlank { "download" }
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        if (!downloadFileExists(fileName)) return fileName
        var counter = 1
        while (downloadFileExists("$base($counter)$ext")) counter++
        return "$base($counter)$ext"
    }

    private fun downloadFileExists(name: String): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            contentResolver.query(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(android.provider.MediaStore.Downloads._ID),
                "${android.provider.MediaStore.Downloads.DISPLAY_NAME}=? AND ${android.provider.MediaStore.Downloads.RELATIVE_PATH}=?",
                arrayOf(name, Environment.DIRECTORY_DOWNLOADS + "/"),
                null
            )?.use { it.count > 0 } ?: false
        } else {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name).exists()
        }
    }

    private fun requestDownload(url: String, contentDisposition: String?, mimeType: String?, fileName: String) {
        // Android 10+ 不需要存储权限，使用 MediaStore
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
                pendingDownload = PendingDownload(url, contentDisposition, mimeType, fileName)
                storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }
        startDownload(url, contentDisposition, mimeType, fileName)
    }

    private fun startDownload(url: String, contentDisposition: String?, mimeType: String?, fileName: String) {
        // 系统 DownloadManager 拿不到 WebView 的 Cookie 和 UA，改用应用内服务下载。
        // 服务直接连接，开启 VPN/tun 时流量由系统自动路由进 tun。
        // 文件名去重和下载记录由服务在真正完成后处理。
        val tab = activeTab
        DownloadService.start(
            this,
            url,
            fileName,
            mimeType,
            tab?.webView?.settings?.userAgentString,
            tab?.url?.takeIf { it.startsWith("http") }
        )
        Toast.makeText(this, getString(R.string.download_started, fileName), Toast.LENGTH_SHORT).show()
    }

    private fun getUniqueFileName(fileName: String): String {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        var target = File(downloadsDir, fileName)
        if (!target.exists()) return fileName

        val dotIndex = fileName.lastIndexOf('.')
        val baseName = if (dotIndex > 0) fileName.substring(0, dotIndex) else fileName
        val extension = if (dotIndex > 0) fileName.substring(dotIndex) else ""

        var counter = 1
        while (true) {
            val newName = "$baseName($counter)$extension"
            target = File(downloadsDir, newName)
            if (!target.exists()) return newName
            counter++
        }
    }

    // ==================== 广告拦截 ====================

    /** 广告/追踪域名列表 */
    private val adDomains = setOf(
        // Google 广告
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "pagead2.googlesyndication.com", "adservice.google.com",
        // "googletagservices.com", // 部分网站功能依赖
        // 成人站常见广告网络
        "juicyads.com", "juicyads.net",
        "exoclick.com", "exosrv.com", "exdynsrv.com",
        "trafficjunky.com", "trafficjunky.net",
        "trafficfactory.biz",
        "trafficstars.com",
        "tsyndicate.com",
        "realsrv.com",
        "syndication.realsrv.com",
        // 弹窗/重定向广告
        "popads.net", "popcash.net", "popunder.net",
        "propellerads.com", "propellerads.net", "propellerpops.com",
        "clickadu.com", "clickaine.com",
        "ad-maven.com", "ad-delivery.net",
        "adtng.com", "adtng.net",
        "hilltopads.net", "hilltopads.com",
        "adxpansion.com",
        "a-ads.com",
        "cpmstar.com",
        // 推送/通知广告
        "pushwelcome.com", "pushame.com", "pushails.com",
        "pushnest.com", "pushgroup.net",
        // 内容推荐广告
        "taboola.com", "taboolasyndication.com",
        "outbrain.com", "mgid.com", "revcontent.com",
        // 追踪
        "adsco.re", "adskeeper.co.uk", "adnium.com",
        "bidgear.com", "advertising.com",
        // 其他常见广告
        "acint.net", "dmp.theadex.com",
        "dischub.com", "s-bid.com",
        // missav 相关广告
        "magsrv.com", "myavlive.com", "bluetrafficstream.com",
        "xxxvjmp.com", "mavrtracktor.com"
    )

    private fun isAdHost(host: String): Boolean {
        return adDomains.any { domain ->
            host == domain || host.endsWith(".$domain")
        }
    }

    private fun findTabByWebView(webView: WebView?): Tab? {
        return tabs.find { it.webView == webView }
    }

    // ==================== 快速拨号 ====================

    private fun setupSpeedDial() {
        speedDialAdapter = SpeedDialAdapter(
            onClickSite = { bookmark -> loadUrl(bookmark.url ?: "") },
            onClickFolder = { folder, children -> showFolderContent(folder, children) },
            onDeleteSite = { bookmark -> confirmDeleteSpeedDial(bookmark) },
            onRenameSite = { bookmark -> showEditBookmarkDialog(bookmark) },
            onDeleteFolder = { folder -> confirmDeleteFolder(folder) },
            onRenameFolder = { folder -> showRenameFolderDialog(folder) },
            onStartDrag = { viewHolder -> itemTouchHelper.startDrag(viewHolder) },
            onBatchDelete = { bookmark -> confirmDeleteSpeedDial(bookmark) },
            onRefreshSite = { bookmark -> refreshSingleSpeedDialIcon(bookmark) },
            onShowLiftMenu = { anchor, actions -> showLiftMenu(anchor, actions, speedDialAdapter) },
            onHideLiftMenu = { hideLiftMenuView() }
        )

        // 提起菜单浮层：点空白处关闭，点卡片本身不穿透
        binding.liftMenuOverlay.setOnClickListener { liftedAdapter?.clearLift() ?: hideLiftMenuView() }
        binding.liftMenuCard.setOnClickListener { /* 吸收点击，避免穿透到浮层关闭 */ }

        binding.rvSpeedDial.apply {
            layoutManager = GridLayoutManager(this@MainActivity, 5)
            adapter = speedDialAdapter
        }

        // 点击空白区域退出批量删除或移动模式
        binding.rvSpeedDial.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                if (binding.rvSpeedDial.findChildViewUnder(event.x, event.y) == null) {
                    if (speedDialAdapter.batchDeleteMode) {
                        speedDialAdapter.exitBatchDeleteMode()
                    }
                    if (speedDialAdapter.hasLifted()) {
                        speedDialAdapter.clearLift()
                    }
                }
            }
            false
        }

        val dragCallback = SpeedDialDragHelper(
            adapter = speedDialAdapter,
            onReorder = { reorderedList ->
                isReordering = true
                lifecycleScope.launch {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        app.database.runInTransaction {
                            kotlinx.coroutines.runBlocking {
                                reorderedList.forEachIndexed { index, item ->
                                    val id = when (item) {
                                        is SpeedDialItem.Site -> item.bookmark.id
                                        is SpeedDialItem.Folder -> item.folder.id
                                    }
                                    bookmarkDao.updatePosition(id, index)
                                }
                            }
                        }
                    }
                    isReordering = false
                }
            },
            onMerge = { dragItem, targetItem ->
                lifecycleScope.launch {
                    val sdFolderId = app.speedDialFolderId
                    when {
                        // 两个站点 → 创建新文件夹
                        dragItem is SpeedDialItem.Site && targetItem is SpeedDialItem.Site -> {
                            val maxPos = bookmarkDao.getMaxPosition(sdFolderId) ?: -1
                            val newFolderId = bookmarkDao.insert(
                                Bookmark(
                                    title = targetItem.bookmark.title,
                                    isFolder = true,
                                    parentId = sdFolderId,
                                    position = maxPos + 1
                                )
                            )
                            bookmarkDao.moveTo(targetItem.bookmark.id, newFolderId)
                            bookmarkDao.moveTo(dragItem.bookmark.id, newFolderId)
                        }
                        // 站点拖到文件夹上 → 移入文件夹
                        dragItem is SpeedDialItem.Site && targetItem is SpeedDialItem.Folder -> {
                            bookmarkDao.moveTo(dragItem.bookmark.id, targetItem.folder.id)
                        }
                        // 文件夹拖到站点上 → 把站点移入文件夹
                        dragItem is SpeedDialItem.Folder && targetItem is SpeedDialItem.Site -> {
                            bookmarkDao.moveTo(targetItem.bookmark.id, dragItem.folder.id)
                        }
                        // 两个文件夹 → 合并
                        dragItem is SpeedDialItem.Folder && targetItem is SpeedDialItem.Folder -> {
                            val children = bookmarkDao.getChildrenList(dragItem.folder.id)
                            for (child in children) {
                                bookmarkDao.moveTo(child.id, targetItem.folder.id)
                            }
                            bookmarkDao.deleteById(dragItem.folder.id)
                        }
                    }
                }
            }
        )

        itemTouchHelper = ItemTouchHelper(dragCallback)
        itemTouchHelper.attachToRecyclerView(binding.rvSpeedDial)

        observeSpeedDial()
    }

    private var speedDialObserverFolderId: Long = -1L
    private var speedDialLiveData: androidx.lifecycle.LiveData<List<Bookmark>>? = null

    private fun observeSpeedDial() {
        lifecycleScope.launch {
            while (app.speedDialFolderId == -1L) {
                kotlinx.coroutines.delay(100)
            }
            attachSpeedDialObserver(app.speedDialFolderId)
        }
    }

    private fun attachSpeedDialObserver(sdFolderId: Long) {
        if (sdFolderId == speedDialObserverFolderId) return
        // 移除旧的观察者
        speedDialLiveData?.removeObservers(this)
        speedDialObserverFolderId = sdFolderId

        speedDialLiveData = bookmarkDao.getChildrenByPosition(sdFolderId)
        speedDialLiveData!!.observe(this) { children ->
            if (isReordering) return@observe
            lifecycleScope.launch {
                val items = mutableListOf<SpeedDialItem>()

                for (child in children) {
                    if (child.isFolder) {
                        val grandChildren = bookmarkDao.getChildrenList(child.id)
                        if (grandChildren.isEmpty()) {
                            // 文件夹没有内容，自动删除
                            bookmarkDao.deleteById(child.id)
                        } else if (grandChildren.size == 1) {
                            // 文件夹只剩一个条目，自动移出到快速拨号根目录并删除空文件夹
                            val only = grandChildren[0]
                            bookmarkDao.moveTo(only.id, sdFolderId)
                            bookmarkDao.deleteById(child.id)
                            items.add(SpeedDialItem.Site(only))
                        } else {
                            items.add(SpeedDialItem.Folder(child, grandChildren))
                        }
                    } else {
                        items.add(SpeedDialItem.Site(child))
                    }
                }

                speedDialAdapter.submitList(items)
                binding.tvEmptySpeedDial.visibility =
                    if (items.isEmpty()) View.VISIBLE else View.GONE
                binding.rvSpeedDial.visibility =
                    if (items.isEmpty()) View.GONE else View.VISIBLE
            }
        }
    }

    // ==================== 快速拨号交互 ====================

    private var openFolderId: Long = -1L
    private lateinit var folderAdapter: SpeedDialAdapter
    private var folderLiveData: androidx.lifecycle.LiveData<List<Bookmark>>? = null
    private var folderObserver: androidx.lifecycle.Observer<List<Bookmark>>? = null

    private fun showFolderContent(folder: Bookmark, children: List<Bookmark>) {
        openFolderId = folder.id

        binding.tvFolderTitle.text = folder.title
        binding.tvFolderTitle.setOnClickListener {
            val input = EditText(this).apply {
                setText(folder.title)
                setPadding(60, 40, 60, 20)
            }
            AlertDialog.Builder(this, R.style.DialogTheme)
                .setTitle(R.string.rename_folder)
                .setView(input)
                .setPositiveButton(R.string.save) { _, _ ->
                    val newName = input.text.toString().trim()
                    if (newName.isNotEmpty()) {
                        lifecycleScope.launch {
                            bookmarkDao.update(folder.copy(title = newName))
                            binding.tvFolderTitle.text = newName
                        }
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        folderAdapter = SpeedDialAdapter(
            onClickSite = { bookmark ->
                closeFolderOverlay()
                loadUrl(bookmark.url ?: "")
            },
            onClickFolder = { _, _ -> },
            onDeleteSite = { bookmark -> confirmDeleteSpeedDial(bookmark) },
            onRenameSite = { bookmark -> showEditBookmarkDialog(bookmark) },
            // 文件夹内的站点提起后可"移出"到快速拨号根目录
            onMoveOutSite = { bookmark ->
                lifecycleScope.launch { bookmarkDao.moveTo(bookmark.id, app.speedDialFolderId) }
            },
            onStartDrag = { viewHolder -> folderItemTouchHelper?.startDrag(viewHolder) },
            onRefreshSite = { bookmark -> refreshSingleSpeedDialIcon(bookmark) },
            onShowLiftMenu = { anchor, actions -> showLiftMenu(anchor, actions, folderAdapter) },
            onHideLiftMenu = { hideLiftMenuView() }
        )

        // 为文件夹内容配置 ItemTouchHelper 用于拖拽排序（与根目录一致：isReordering 保护写库期间外层 LiveData observer 触发）
        // 文件夹内只含站点、不支持嵌套文件夹，故关闭"中心悬停合并"
        val folderDragCallback = SpeedDialDragHelper(
            adapter = folderAdapter,
            allowMerge = false,
            onReorder = { reorderedList ->
                isReordering = true
                lifecycleScope.launch {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        app.database.runInTransaction {
                            kotlinx.coroutines.runBlocking {
                                reorderedList.forEachIndexed { index, item ->
                                    val id = when (item) {
                                        is SpeedDialItem.Site -> item.bookmark.id
                                        is SpeedDialItem.Folder -> item.folder.id
                                    }
                                    bookmarkDao.updatePosition(id, index)
                                }
                            }
                        }
                    }
                    isReordering = false
                }
            }
        )
        folderItemTouchHelper = ItemTouchHelper(folderDragCallback)

        binding.rvFolderItems.apply {
            layoutManager = GridLayoutManager(this@MainActivity, 4)
            adapter = folderAdapter
        }
        folderItemTouchHelper!!.attachToRecyclerView(binding.rvFolderItems)

        // 给 folderAdapter 接上 LiveData，让数据库写入后能自动同步回 adapter
        // 这跟根目录 attachSpeedDialObserver 的模式完全一致，由此修复"拖完松手回弹"的问题
        detachFolderObserver()
        folderLiveData = bookmarkDao.getChildrenByPosition(folder.id)
        folderObserver = androidx.lifecycle.Observer { items ->
            if (isReordering) return@Observer
            when {
                items.isEmpty() -> {
                    lifecycleScope.launch {
                        bookmarkDao.deleteById(folder.id)
                    }
                    closeFolderOverlay()
                }
                items.size == 1 -> {
                    lifecycleScope.launch {
                        bookmarkDao.moveTo(items[0].id, app.speedDialFolderId)
                        bookmarkDao.deleteById(folder.id)
                    }
                    closeFolderOverlay()
                }
                else -> {
                    folderAdapter.submitList(items.map { SpeedDialItem.Site(it) })
                }
            }
        }
        folderLiveData!!.observe(this, folderObserver!!)

        binding.folderOverlay.setOnClickListener { closeFolderOverlay() }
        binding.folderCard.setOnClickListener { /* 阻止穿透 */ }

        binding.folderOverlay.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED ->
                    event.clipDescription?.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) == true
                DragEvent.ACTION_DROP -> {
                    val bookmark = event.localState as? Bookmark ?: return@setOnDragListener false
                    lifecycleScope.launch {
                        bookmarkDao.moveTo(bookmark.id, app.speedDialFolderId)
                        // LiveData 会自动刷新 folderAdapter
                    }
                    true
                }
                else -> true
            }
        }

        binding.folderCard.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED ->
                    event.clipDescription?.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) == true
                DragEvent.ACTION_DROP -> true
                else -> true
            }
        }

        binding.folderOverlay.visibility = View.VISIBLE
    }

    private fun closeFolderOverlay() {
        // 收起文件夹内可能残留的提起菜单
        if (::folderAdapter.isInitialized && folderAdapter.hasLifted()) folderAdapter.clearLift()
        detachFolderObserver()
        binding.folderOverlay.visibility = View.GONE
        openFolderId = -1L
    }

    private fun detachFolderObserver() {
        folderObserver?.let { obs -> folderLiveData?.removeObserver(obs) }
        folderLiveData = null
        folderObserver = null
    }

    private fun showRenameFolderDialog(folder: Bookmark) {
        val input = EditText(this).apply {
            setText(folder.title)
            setPadding(60, 40, 60, 20)
        }
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle(R.string.rename_folder)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    lifecycleScope.launch { bookmarkDao.update(folder.copy(title = newName)) }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmDeleteFolder(folder: Bookmark) {
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle(R.string.confirm_delete)
            .setMessage("确定要删除「${folder.title}」文件夹及其所有内容吗？\n此操作不可撤销。")
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    deleteFolderRecursive(folder.id)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 递归删除文件夹及其所有子内容 */
    private suspend fun deleteFolderRecursive(folderId: Long) {
        val children = bookmarkDao.getChildrenList(folderId)
        for (child in children) {
            if (child.isFolder) {
                deleteFolderRecursive(child.id)
            }
            bookmarkDao.deleteById(child.id)
        }
        bookmarkDao.deleteById(folderId)
    }

    private fun showEditBookmarkDialog(bookmark: Bookmark) {
        val input = EditText(this).apply {
            setText(bookmark.title)
            setPadding(60, 40, 60, 20)
        }
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("编辑名称")
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val newTitle = input.text.toString().trim()
                if (newTitle.isNotEmpty()) {
                    lifecycleScope.launch { bookmarkDao.update(bookmark.copy(title = newTitle)) }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ==================== 地址栏 ====================

    private fun setupUrlBar() {
        binding.etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                val input = binding.etUrl.text.toString().trim()
                if (input.isNotEmpty()) {
                    loadUrl(normalizeUrl(input))
                }
                true
            } else false
        }
    }

    private fun normalizeUrl(input: String): String {
        if (input.contains(".") && !input.contains(" ")) {
            if (!input.startsWith("http://") && !input.startsWith("https://")) {
                return "https://$input"
            }
            return input
        }
        return "https://www.google.com/search?q=${Uri.encode(input)}"
    }

    // ==================== 底部栏 ====================

    private fun setupBottomBar() {
        binding.btnBack.setOnClickListener {
            // 首页被当作历史中的一页：在首页时后退回到进入首页前浏览的网页
            if (!isShowingWebView) {
                restoreWebPageFromHome()
            } else {
                activeTab?.webView?.let { if (it.canGoBack()) it.goBack() }
            }
        }

        binding.btnForward.setOnClickListener {
            if (isShowingWebView) {
                activeTab?.webView?.let { if (it.canGoForward()) it.goForward() }
            }
        }

        binding.btnHome.setOnClickListener {
            // 从网页进入首页时，把首页记成当前网页之上的一条历史记录
            val url = activeTab?.url
            showHomePage(fromWebPage = isShowingWebView && url != null && url != "about:blank")
        }

        // 底部新建标签按钮：新建一个标签页并显示主页
        binding.btnNewTabBottom.setOnClickListener { createNewTab() }

        binding.btnTabs.setOnClickListener { toggleTabOverlay() }

        // 在标签按钮上向上滑动：关闭当前标签页（并抑制随后的单击，避免误打开标签浮层）
        setupTabsSwipeClose()

        // 在底部工具栏左右滑动切换标签：左滑→下一个，右滑→上一个
        binding.bottomBar.onSwipeLeft = { switchToAdjacentTab(forward = true) }
        binding.bottomBar.onSwipeRight = { switchToAdjacentTab(forward = false) }

        // 拖动右侧阅读进度条：按比例直接跳转当前标签的 WebView 滚动位置
        binding.scrollProgressBar.onDragTo = { progress ->
            activeTab?.webView?.let { wv ->
                val contentHeightPx = (wv.contentHeight * wv.scale).roundToInt()
                val maxScroll = (contentHeightPx - wv.height).coerceAtLeast(0)
                wv.scrollTo(0, (maxScroll * progress).roundToInt())
            }
        }
    }

    /** 切换到相邻标签；到达两端不循环。 */
    private fun switchToAdjacentTab(forward: Boolean) {
        if (tabs.size <= 1) return
        val current = activeTab ?: return
        val index = tabs.indexOf(current)
        if (index < 0) return
        val newIndex = if (forward) index + 1 else index - 1
        if (newIndex < 0 || newIndex >= tabs.size) return
        switchToTab(tabs[newIndex])
    }

    /**
     * 标签按钮手势：在按钮上向上滑动关闭当前标签页。
     * 触发后消费抬起事件，抑制随后的单击（避免误打开标签浮层）。
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupTabsSwipeClose() {
        // 向上滑动关闭的位移阈值：取系统 touchSlop 的 3 倍，避免与轻微抖动/点击混淆
        val swipeUpThreshold = ViewConfiguration.get(this).scaledTouchSlop * 3
        var downY = 0f
        var closeFired = false
        binding.btnTabs.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    closeFired = false
                    downY = event.y
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    // 向上滑动超过阈值：关闭当前标签页
                    if (!closeFired && downY - event.y > swipeUpThreshold) {
                        closeFired = true
                        val tab = activeTab
                        if (tab != null) {
                            closeTab(tab)
                            Toast.makeText(this, "已关闭标签页（剩 ${tabs.size} 个）", Toast.LENGTH_SHORT).show()
                        }
                    }
                    false
                }
                MotionEvent.ACTION_UP -> {
                    // 上滑已触发关闭时，消费抬起事件以抑制随后的单击
                    closeFired
                }
                else -> false
            }
        }
    }

    // ==================== 菜单 ====================

    private fun setupMenuButton() {
        binding.btnRefresh.setOnClickListener {
            if (isShowingWebView) {
                activeTab?.webView?.reload()
            } else {
                Toast.makeText(this, "请先浏览一个网页", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnMore.setOnClickListener { view ->
            val popup = PopupMenu(this, view)
            popup.menuInflater.inflate(R.menu.main_menu, popup.menu)

            val loginItem = popup.menu.findItem(R.id.action_login)
            loginItem.title = if (cloudSync.isLoggedIn) getString(R.string.sign_out)
            else getString(R.string.sign_in)

            val volumeToggleItem = popup.menu.findItem(R.id.action_volume_scroll_toggle)
            volumeToggleItem.title = "音量键翻页:" + if (volumeScrollEnabled) "开" else "关"

            val t2sToggleItem = popup.menu.findItem(R.id.action_t2s_toggle)
            t2sToggleItem.title = "繁转简:" + if (t2sEnabled) "开" else "关"

            val desktopModeItem = popup.menu.findItem(R.id.action_desktop_mode_toggle)
            desktopModeItem.title = "桌面模式:" + if (desktopModeEnabled) "开" else "关"

            val bigFontModeItem = popup.menu.findItem(R.id.action_big_font_mode_toggle)
            bigFontModeItem.title = "放大字体模式(当前页面):" + if (activeTab?.bigFontModeEnabled == true) "开" else "关"

            val tiebaModeItem = popup.menu.findItem(R.id.action_tieba_mode_toggle)
            tiebaModeItem.title = "百度贴吧模式:" + if (tiebaModeEnabled) "开" else "关"

            val tiebaFontItem = popup.menu.findItem(R.id.action_tieba_font_adjust)
            tiebaFontItem.title = "百度帖子字体调整(${tiebaFontZoom}%)"

            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.action_find_in_page -> {
                        if (isShowingWebView) {
                            showFindBar()
                        } else {
                            Toast.makeText(this, "请先浏览一个网页", Toast.LENGTH_SHORT).show()
                        }
                        true
                    }
                    R.id.action_save_mhtml -> {
                        saveCurrentPageAsMhtml()
                        true
                    }
                    R.id.action_open_mhtml -> {
                        openMhtmlFile()
                        true
                    }
                    R.id.action_bookmarks -> {
                        startActivity(Intent(this, BookmarkActivity::class.java))
                        true
                    }
                    R.id.action_history -> {
                        startActivity(Intent(this, HistoryActivity::class.java))
                        true
                    }
                    R.id.action_downloads -> {
                        startActivity(Intent(this, com.swiftbrowser.ui.download.DownloadActivity::class.java))
                        true
                    }
                    R.id.action_add_bookmark -> {
                        if (isShowingWebView && currentUrl != null) {
                            addCurrentPageToBookmark()
                        } else {
                            Toast.makeText(this, "请先浏览一个网页", Toast.LENGTH_SHORT).show()
                        }
                        true
                    }
                    R.id.action_add_speed_dial -> {
                        if (isShowingWebView && currentUrl != null) {
                            addCurrentPageToSpeedDial()
                        } else {
                            Toast.makeText(this, "请先浏览一个网页", Toast.LENGTH_SHORT).show()
                        }
                        true
                    }
                    R.id.action_refresh_speed_dial -> {
                        AlertDialog.Builder(this, R.style.DialogTheme)
                            .setTitle("刷新快速拨号")
                            .setMessage("将清除图标缓存并重新联网获取所有快速拨号的图标，确定要刷新吗？")
                            .setPositiveButton("确定") { _, _ -> refreshSpeedDialIcons() }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                        true
                    }
                    R.id.action_batch_delete -> {
                        speedDialAdapter.enterBatchDeleteMode()
                        true
                    }
                    R.id.action_volume_scroll_toggle -> {
                        volumeScrollEnabled = !volumeScrollEnabled
                        Toast.makeText(
                            this,
                            "音量键翻页已" + if (volumeScrollEnabled) "开启" else "关闭",
                            Toast.LENGTH_SHORT
                        ).show()
                        true
                    }
                    R.id.action_volume_scroll_amount -> {
                        showVolumeScrollAmountDialog()
                        true
                    }
                    R.id.action_t2s_toggle -> {
                        t2sEnabled = !t2sEnabled
                        Toast.makeText(
                            this,
                            "繁转简已" + if (t2sEnabled) "开启" else "关闭",
                            Toast.LENGTH_SHORT
                        ).show()
                        val webView = activeTab?.webView
                        if (t2sEnabled) {
                            // 立即对当前所有标签页应用转换
                            for (tab in tabs) {
                                tab.webView?.let { applyT2S(it) }
                            }
                            // MHT 页面脚本被 sandbox 禁用，改用转换后的副本重新加载
                            reloadMhtmlForT2S(webView, true)
                        } else {
                            // 关闭时重新加载当前页以恢复原文；MHT 页面换回原始副本
                            if (!reloadMhtmlForT2S(webView, false)) {
                                webView?.reload()
                            }
                        }
                        true
                    }
                    R.id.action_desktop_mode_toggle -> {
                        desktopModeEnabled = !desktopModeEnabled
                        Toast.makeText(
                            this,
                            "桌面模式已" + if (desktopModeEnabled) "开启" else "关闭",
                            Toast.LENGTH_SHORT
                        ).show()
                        // 对所有标签页应用新模式并重新加载，使布局生效
                        for (tab in tabs) {
                            tab.webView?.let { webView ->
                                applyDesktopMode(webView, desktopModeEnabled)
                                // 贴吧页始终走桌面模式：全局桌面模式关闭时也要重新套回贴吧配置
                                if (tab.tiebaModeActive) applyTiebaPageMode(webView)
                                webView.reload()
                            }
                        }
                        true
                    }
                    R.id.action_tieba_mode_toggle -> {
                        tiebaModeEnabled = !tiebaModeEnabled
                        Toast.makeText(
                            this,
                            "百度贴吧模式已" + if (tiebaModeEnabled) "开启（打开贴吧自动桌面版+大字体）" else "关闭",
                            Toast.LENGTH_SHORT
                        ).show()
                        for (tab in tabs) {
                            val webView = tab.webView ?: continue
                            if (tiebaModeEnabled && isTiebaUrl(tab.url)) {
                                // 开启：当前就在贴吧的标签立即切桌面+大字并重新加载（桌面 UA 需在请求前生效）
                                applyTiebaPageMode(webView)
                                webView.reload()
                            } else if (!tiebaModeEnabled && tab.tiebaModeActive) {
                                // 关闭：把贴吧页恢复成普通模式
                                tab.tiebaModeActive = false
                                unregisterTiebaContentFont(webView)
                                applyDesktopMode(webView, desktopModeEnabled)
                                applyBigFontMode(webView, tab.bigFontModeEnabled, tab.bigFontTextZoom)
                                webView.reload()
                            }
                        }
                        if (!tiebaModeEnabled) binding.tiebaFontBar.visibility = View.GONE
                        true
                    }
                    R.id.action_tieba_font_adjust -> {
                        if (!tiebaModeEnabled) {
                            Toast.makeText(this, "请先开启百度贴吧模式", Toast.LENGTH_SHORT).show()
                        } else {
                            // 再次点击菜单项可收起，屏幕上方出现 A− / A＋ 调整条
                            val show = binding.tiebaFontBar.visibility != View.VISIBLE
                            binding.tiebaFontBar.visibility = if (show) View.VISIBLE else View.GONE
                            if (show) updateTiebaFontBarLabel()
                        }
                        true
                    }
                    R.id.action_big_font_mode_toggle -> {
                        val tab = activeTab
                        if (tab == null) {
                            Toast.makeText(this, "请先浏览一个网页", Toast.LENGTH_SHORT).show()
                        } else {
                            tab.bigFontModeEnabled = !tab.bigFontModeEnabled
                            tab.bigFontPageUrl = if (tab.bigFontModeEnabled) {
                                tab.url ?: tab.webView?.url
                            } else {
                                null
                            }
                            Toast.makeText(
                                this,
                                "放大字体模式已" + if (tab.bigFontModeEnabled) "开启（双指捏合调字号，文字自动换行，仅当前页面有效，跳转其它页面自动关闭）" else "关闭",
                                Toast.LENGTH_SHORT
                            ).show()
                            // 只对当前页面实时生效，其他页面不受影响，无需重新加载
                            tab.webView?.let { webView ->
                                if (tab.tiebaModeActive) {
                                    // 贴吧页的字号由贴吧模式统一管理，保持超大字体
                                    applyTiebaPageMode(webView)
                                } else {
                                    applyBigFontMode(webView, tab.bigFontModeEnabled, tab.bigFontTextZoom)
                                }
                            }
                        }
                        true
                    }
                    R.id.action_login -> {
                        if (cloudSync.isLoggedIn) {
                            cloudSync.logout()
                            Toast.makeText(this, "已退出登录", Toast.LENGTH_SHORT).show()
                        } else {
                            startActivity(Intent(this, LoginActivity::class.java))
                        }
                        true
                    }
                    else -> false
                }
            }
            popup.show()
        }
    }

    // ==================== 长按提起菜单 ====================

    /** 当前持有提起态的适配器（根目录 / 文件夹内），用于关闭菜单时清除对应状态 */
    private var liftedAdapter: SpeedDialAdapter? = null

    /** 在锚点（被提起的图标）附近弹出大菜单 */
    private fun showLiftMenu(anchor: View, actions: List<LiftAction>, source: SpeedDialAdapter) {
        liftedAdapter = source

        val container = binding.liftMenuContainer
        container.removeAllViews()
        for (action in actions) {
            val btn = layoutInflater.inflate(
                R.layout.item_lift_menu_button, container, false
            ) as TextView
            btn.text = action.label
            if (action.destructive) {
                btn.setTextColor(ContextCompat.getColor(this, R.color.red))
            }
            btn.setOnClickListener {
                source.clearLift()
                action.onClick()
            }
            container.addView(btn)
        }

        binding.liftMenuOverlay.visibility = View.VISIBLE
        // 等卡片测量完成后再定位到图标旁边
        binding.liftMenuCard.post {
            val a = IntArray(2)
            anchor.getLocationOnScreen(a)
            val o = IntArray(2)
            binding.liftMenuOverlay.getLocationOnScreen(o)
            val ax = a[0] - o[0]
            val ay = a[1] - o[1]
            val cw = binding.liftMenuCard.width
            val ch = binding.liftMenuCard.height
            val ow = binding.liftMenuOverlay.width
            val oh = binding.liftMenuOverlay.height
            val gap = dpToPx(8)

            var x = ax + anchor.width / 2 - cw / 2
            var y = ay + anchor.height + gap
            // 下方放不下就放到图标上方
            if (y + ch > oh - gap) y = ay - ch - gap
            x = x.coerceIn(gap, (ow - cw - gap).coerceAtLeast(gap))
            y = y.coerceIn(gap, (oh - ch - gap).coerceAtLeast(gap))

            binding.liftMenuCard.translationX = x.toFloat()
            binding.liftMenuCard.translationY = y.toFloat()
        }
    }

    /** 仅收起菜单视图（提起态的清除由适配器负责） */
    private fun hideLiftMenuView() {
        binding.liftMenuOverlay.visibility = View.GONE
        binding.liftMenuContainer.removeAllViews()
        liftedAdapter = null
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private fun refreshSpeedDialIcons() {
        lifecycleScope.launch {
            // 清除 Glide 磁盘缓存（必须在 IO 线程）
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.bumptech.glide.Glide.get(this@MainActivity).clearDiskCache()
            }
            // 清除 Glide 内存缓存（必须在主线程）
            com.bumptech.glide.Glide.get(this@MainActivity).clearMemory()
            // 清除 FaviconProvider 的 link 图标缓存
            FaviconProvider.clearLinkIconCache()
            // 收集当前所有快速拨号（站点 + 文件夹子项）的 URL，标记它们本轮需要联网重取。
            // 平时加载只读缓存，只有这里标记过的 URL 才会真正走网络。
            val refreshUrls = mutableListOf<String>()
            speedDialAdapter.getDisplayList().forEach { item ->
                when (item) {
                    is SpeedDialItem.Site -> item.bookmark.url?.let { refreshUrls.add(it) }
                    is SpeedDialItem.Folder -> item.children.forEach { c -> c.url?.let { refreshUrls.add(it) } }
                }
            }
            FaviconProvider.beginForceRefresh(refreshUrls)
            // 通知适配器重新绑定所有项，触发图标重新加载
            speedDialAdapter.notifyDataSetChanged()
            Toast.makeText(this@MainActivity, "图标已刷新", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 单独刷新一个快速拨号的图标（长按 →「刷新此快速拨号」）。
     * 只清这一个站点的缓存并标记它需要联网重取，其余快速拨号不受影响。
     */
    private fun refreshSingleSpeedDialIcon(bookmark: Bookmark) {
        val url = bookmark.url
        if (url.isNullOrEmpty()) {
            Toast.makeText(this, "该项没有网址，无法刷新", Toast.LENGTH_SHORT).show()
            return
        }
        // 只清这个站点解析出来的 <link> 图标地址，让刷新时重新解析网页
        FaviconProvider.clearLinkIconCacheFor(url)
        FaviconProvider.markForceRefresh(url)
        // 重绑对应条目触发重新加载。联网重取的标记只会被消费一次，所以要先重绑用户正看着的那个列表：
        // 在文件夹弹层里刷新时，等图标下载落盘后再重绑根列表，让文件夹缩略图也读到新图标
        val inFolderOverlay = binding.folderOverlay.visibility == View.VISIBLE &&
                ::folderAdapter.isInitialized && folderAdapter.rebindBookmark(bookmark.id)
        if (inFolderOverlay) {
            binding.rvSpeedDial.postDelayed({ speedDialAdapter.rebindBookmark(bookmark.id) }, 3000)
        } else if (!speedDialAdapter.rebindBookmark(bookmark.id)) {
            speedDialAdapter.notifyDataSetChanged()
        }
        Toast.makeText(this, "正在刷新图标…", Toast.LENGTH_SHORT).show()
    }

    // ==================== 繁转简 ====================

    /**
     * 对指定 WebView 应用桌面模式或普通模式。
     * 桌面模式：使用桌面版 User-Agent，并以宽视口渲染（让网站返回桌面布局）。
     * 普通模式：恢复移动版 User-Agent。
     */
    private fun applyDesktopMode(webView: WebView, enabled: Boolean) {
        val settings = webView.settings
        if (enabled) {
            settings.userAgentString = desktopUserAgent

            // 仅改 UA 对 GitHub 这类「响应式」网站无效——它们不看 UA，只看视口宽度，
            // 用 CSS @media 断点决定显示手机版还是桌面版布局。
            // 这里把网页声明的 viewport 宽度强制改成 DESKTOP_WIDTH_PX（桌面宽度），
            // 让网页的 @media 命中桌面断点。
            registerDesktopViewport(webView)
            // 把桌面宽度缩放贴合屏幕，避免桌面布局出来后还要左右拖动。
            val screenWidthPx = resources.displayMetrics.widthPixels
            val scale = (screenWidthPx.toDouble() / DESKTOP_WIDTH_PX * 100).toInt()
            webView.setInitialScale(scale.coerceIn(1, 1000))
        } else {
            settings.userAgentString = mobileUserAgent
            unregisterDesktopViewport(webView)
            webView.setInitialScale(0)
        }
        // 两种模式都保持宽视口与缩略概览，确保页面正确适配
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        // 桌面模式与放大字体模式叠加时，同步一下视口策略
        updateBigFontViewport(webView, findTabByWebView(webView)?.bigFontModeEnabled == true)
    }

    // ==================== 百度贴吧模式 ====================

    /** 判断 URL 是否属于百度贴吧（tieba.baidu.com 及其子域） */
    private fun isTiebaUrl(url: String?): Boolean {
        if (url.isNullOrEmpty()) return false
        val host = try { Uri.parse(url).host?.lowercase() } catch (_: Exception) { null }
        return host != null && (host == "tieba.baidu.com" || host.endsWith(".tieba.baidu.com"))
    }

    /**
     * 根据即将加载的 URL 应用或撤销百度贴吧模式。
     * 进入贴吧页：桌面版 UA + 桌面视口 + 超大帖子字体；
     * 离开贴吧页：恢复全局桌面模式和该标签自己的放大字体设置。
     * 必须在 loadUrl / 链接请求发出前调用，桌面 UA 才会对本次加载生效。
     */
    private fun applyTiebaModeForUrl(webView: WebView, url: String?) {
        val tab = findTabByWebView(webView) ?: return
        val wanted = tiebaModeEnabled && isTiebaUrl(url)
        if (wanted == tab.tiebaModeActive) return
        tab.tiebaModeActive = wanted
        if (wanted) {
            applyTiebaPageMode(webView)
        } else {
            unregisterTiebaContentFont(webView)
            applyDesktopMode(webView, desktopModeEnabled)
            applyBigFontMode(webView, tab.bigFontModeEnabled, tab.bigFontTextZoom)
        }
    }

    /**
     * 贴吧页固定使用桌面布局，并只放大帖子正文文字。
     * 明确关闭系统 textZoom（它会把作者/按钮/侧栏一起放大），改由注入脚本按比例放大正文。
     */
    private fun applyTiebaPageMode(webView: WebView) {
        findTabByWebView(webView)?.tiebaModeActive = true
        // 先切桌面 UA/视口；保持 1024px 桌面视口（不会被压成设备宽度）
        applyDesktopMode(webView, true)
        // 恢复全局字号缩放，避免作者、吧名、按钮也跟着变大
        applyBigFontMode(webView, false)
        registerTiebaContentFont(webView)
    }

    /** 屏幕上方 +/− 字体调整条：绑定按钮并显示当前字号 */
    private fun setupTiebaFontBar() {
        binding.tiebaFontMinus.setOnClickListener { adjustTiebaFontZoom(-TIEBA_FONT_ZOOM_STEP) }
        binding.tiebaFontPlus.setOnClickListener { adjustTiebaFontZoom(TIEBA_FONT_ZOOM_STEP) }
        binding.tiebaFontClose.setOnClickListener { binding.tiebaFontBar.visibility = View.GONE }
        updateTiebaFontBarLabel()
    }

    private fun updateTiebaFontBarLabel() {
        binding.tiebaFontValue.text = "${tiebaFontZoom}%"
    }

    private fun adjustTiebaFontZoom(delta: Int) {
        tiebaFontZoom = tiebaFontZoom + delta
        updateTiebaFontBarLabel()
        // 只调整帖子正文的字号：对所有正在贴吧模式的标签重新注册脚本（带上新比例）并立即应用
        for (tab in tabs) {
            if (!tab.tiebaModeActive) continue
            tab.webView?.let { webView -> registerTiebaContentFont(webView) }
        }
    }

    /**
     * 放大字体模式只针对开启时的当前页面有效：导航到其它 URL 时自动关闭该标签的模式，
     * 新页面恢复普通字号。同一页面刷新或仅 #hash 变化（页内锚点）不受影响。
     */
    /** 记录放大字体模式的字号，并记住为以后打开本地文件时的默认比例 */
    private fun updateBigFontTextZoom(webView: WebView, zoom: Int) {
        findTabByWebView(webView)?.bigFontTextZoom = zoom
        lastBigFontTextZoom = zoom
    }

    /** 打开本地文件（file://）时默认进入放大字体模式，并应用上次调节的字号比例 */
    private fun enableBigFontForLocalFile(tab: Tab, pageUrl: String) {
        val zoom = lastBigFontTextZoom
        tab.bigFontTextZoom = zoom
        tab.bigFontModeEnabled = true
        tab.bigFontPageUrl = pageUrl
        tab.webView?.let { applyBigFontMode(it, true, zoom) }
    }

    private fun clearBigFontModeIfLeavingPage(webView: WebView, targetUrl: String?) {
        val tab = findTabByWebView(webView) ?: return
        if (!tab.bigFontModeEnabled) return
        val currentUrl = tab.bigFontPageUrl ?: tab.url
        if (currentUrl != null && targetUrl != null && isSamePageUrl(currentUrl, targetUrl)) return
        tab.bigFontModeEnabled = false
        tab.bigFontPageUrl = null
        if (tab.tiebaModeActive) {
            // 贴吧页的字号由贴吧模式统一管理
            applyTiebaPageMode(webView)
        } else {
            applyBigFontMode(webView, false)
        }
    }

    /** 比较两个 URL 是否指向同一页面（忽略 #hash 片段） */
    private fun isSamePageUrl(a: String, b: String): Boolean {
        fun stripFragment(url: String): String {
            val idx = url.indexOf('#')
            return if (idx >= 0) url.substring(0, idx) else url
        }
        return stripFragment(a) == stripFragment(b)
    }

    /**
     * 放大字体模式：关闭系统原生的画面级双指缩放（会导致横向溢出、需要左右滑动），
     * 改由 SelectionWebView 自己接管双指手势，只调节 textZoom（字号）；
     * 同时注入标准重排样式，让文字/图片/表格随字号在屏宽内自动换行。
     */
    private fun applyBigFontMode(
        webView: WebView,
        enabled: Boolean,
        textZoom: Int = BIG_FONT_TEXT_ZOOM
    ) {
        val settings = webView.settings
        settings.textZoom = if (enabled) {
            textZoom.coerceIn(MIN_TEXT_ZOOM, MAX_TEXT_ZOOM)
        } else {
            100
        }
        settings.setSupportZoom(!enabled)
        settings.builtInZoomControls = !enabled
        if (enabled) {
            registerBigFontReflow(webView)
            updateBigFontViewport(webView, true)
            // document-start 只对「下一次」导航生效，当前已加载的页面立即注入
            if (!webView.url.isNullOrEmpty()) {
                webView.evaluateJavascript(bigFontReflowScript, null)
            }
        } else {
            unregisterBigFontReflow(webView)
            updateBigFontViewport(webView, false)
            if (!webView.url.isNullOrEmpty()) {
                webView.evaluateJavascript(bigFontReflowRemoveScript, null)
            }
        }
    }

    /**
     * 放大字体模式把页面 viewport 强制成设备宽度，文字才会按屏幕宽度重新换行。
     * 桌面模式已经用 1024px 视口 + 整体缩放适配屏幕，两者叠加时以桌面模式为准，
     * 避免把桌面布局强行压成手机单栏。
     */
    private fun updateBigFontViewport(webView: WebView, bigFontEnabled: Boolean) {
        val shouldForce = bigFontEnabled && !isDesktopRenderingActive(webView)
        if (shouldForce) {
            if (!bigFontViewportScripts.containsKey(webView) &&
                WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                bigFontViewportScripts[webView] =
                    WebViewCompat.addDocumentStartJavaScript(webView, bigFontViewportScript, setOf("*"))
            }
            if (!webView.url.isNullOrEmpty()) {
                webView.evaluateJavascript(bigFontViewportScript, null)
            }
        } else {
            bigFontViewportScripts.remove(webView)?.remove()
            if (!bigFontEnabled && !isDesktopRenderingActive(webView) && !webView.url.isNullOrEmpty()) {
                webView.evaluateJavascript(bigFontViewportRestoreScript, null)
            }
        }
    }

    /**
     * 当前 WebView 是否正以「桌面版布局」渲染：全局桌面模式，或该页面命中了百度贴吧模式。
     * 桌面版布局自己用 1024px 视口 + 整体缩放适配屏幕，不能再被放大字体模式强行压成设备宽度。
     */
    private fun isDesktopRenderingActive(webView: WebView): Boolean =
        desktopModeEnabled || findTabByWebView(webView)?.tiebaModeActive == true

    /**
     * 放大字体模式重排脚本：优先用 document-start 注入（渲染前生效、无闪烁）；
     * 不支持时由 WebViewClient.onPageStarted 回退注入。
     */
    private fun registerBigFontReflow(webView: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        if (bigFontScripts.containsKey(webView)) return
        bigFontScripts[webView] =
            WebViewCompat.addDocumentStartJavaScript(webView, bigFontReflowScript, setOf("*"))
    }

    private fun unregisterBigFontReflow(webView: WebView) {
        bigFontScripts.remove(webView)?.remove()
    }

    /**
     * 贴吧模式「只放大正文」脚本：优先 document-start 注入（此后每次导航都自动生效），
     * 并对当前已加载的页面立即执行一次。
     * 字号会随 +/− 变化，所以每次都重新注册，保证脚本里嵌入的是最新比例。
     */
    private fun registerTiebaContentFont(webView: WebView) {
        val script = tiebaContentFontScript(tiebaFontZoom / 100.0)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            tiebaFontScripts.remove(webView)?.remove()
            tiebaFontScripts[webView] =
                WebViewCompat.addDocumentStartJavaScript(webView, script, setOf("*"))
        }
        // 只在当前确实停在贴吧页时立即注入；即将导航到贴吧时由 document-start 脚本在新页面生效，
        // 避免把放大样式短暂作用到正在离开的非贴吧页面。
        if (isTiebaUrl(webView.url)) {
            webView.evaluateJavascript(script, null)
        }
    }

    private fun unregisterTiebaContentFont(webView: WebView) {
        tiebaFontScripts.remove(webView)?.remove()
    }

    /**
     * 桌面模式视口注入：用 document-start 脚本在页面渲染前就把
     * <meta name="viewport"> 的宽度强制成桌面宽度，使响应式网站命中桌面布局。
     * 优先用 androidx.webkit 的 DOCUMENT_START_SCRIPT（渲染前注入，无闪烁）；
     * 不支持时退回到 onPageStarted 阶段注入（见 WebViewClient）。
     */
    private fun registerDesktopViewport(webView: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        if (desktopScripts.containsKey(webView)) return
        desktopScripts[webView] =
            WebViewCompat.addDocumentStartJavaScript(webView, desktopViewportScript, setOf("*"))
    }

    private fun unregisterDesktopViewport(webView: WebView) {
        desktopScripts.remove(webView)?.remove()
    }

    // ==================== MHTML 繁转简 ====================
    // WebView 把 MHTML 归档当作 sandbox 文档加载，脚本执行被禁止（连 evaluateJavascript
    // 也会被拦，logcat 里能看到 "document's frame is sandboxed"），所以 .mht 页面不能像
    // 普通网页那样注入 JS 转换。这里改为在加载前直接改写归档里的主 HTML 文本。

    /** assets/t2s.json 的 Kotlin 版字典，供文件级转换使用（首次调用后缓存）。 */
    private var t2sMapCache: Map<String, String>? = null

    private fun t2sMap(): Map<String, String> {
        t2sMapCache?.let { return it }
        val json = org.json.JSONObject(
            assets.open("t2s.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        )
        val map = HashMap<String, String>(json.length() * 2)
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            map[key] = json.optString(key)
        }
        t2sMapCache = map
        return map
    }

    /** 逐字符查表转换，兼容字典里用代理对表示的扩展字。 */
    private fun convertChars(text: String, map: Map<String, String>): String {
        var i = 0
        val sb = StringBuilder(text.length)
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                val pair = text.substring(i, i + 2)
                sb.append(map[pair] ?: pair)
                i += 2
            } else {
                val one = c.toString()
                sb.append(map[one] ?: one)
                i++
            }
        }
        return sb.toString()
    }

    /**
     * 只转换标签之外的文本，跳过 <script>/<style>/<textarea> 的内容，
     * 避免把脚本代码和用户输入改坏。
     */
    private fun convertHtml(html: String, map: Map<String, String>): String {
        val sb = StringBuilder(html.length)
        var i = 0
        while (i < html.length) {
            val lt = html.indexOf('<', i)
            if (lt < 0) {
                sb.append(convertChars(html.substring(i), map))
                break
            }
            if (lt > i) sb.append(convertChars(html.substring(i, lt), map))
            val gt = findTagEnd(html, lt)
            if (gt < 0) {
                sb.append(html.substring(lt))
                break
            }
            val tag = html.substring(lt, gt)
            sb.append(tag)
            i = gt
            val name = tagName(tag)
            if (!tag.startsWith("</") && (name == "script" || name == "style" || name == "textarea")) {
                // 原始文本元素：整段原样复制到结束标签，不转换
                val close = html.indexOf("</$name", i, ignoreCase = true)
                if (close < 0) {
                    sb.append(html.substring(i))
                    break
                }
                val closeGt = findTagEnd(html, close)
                if (closeGt < 0) {
                    sb.append(html.substring(i))
                    break
                }
                sb.append(html.substring(i, closeGt))
                i = closeGt
            }
        }
        return sb.toString()
    }

    /** 返回标签结束符 '>' 之后的下标；找不到返回 -1，引号内的 '>' 不算结束。 */
    private fun findTagEnd(s: String, start: Int): Int {
        var i = start + 1
        var quote = '\u0000'
        while (i < s.length) {
            val c = s[i]
            if (quote != '\u0000') {
                if (c == quote) quote = '\u0000'
            } else if (c == '"' || c == '\'') {
                quote = c
            } else if (c == '>') {
                return i + 1
            }
            i++
        }
        return -1
    }

    private fun tagName(tag: String): String {
        var i = 1
        if (i < tag.length && (tag[i] == '/' || tag[i] == '!' || tag[i] == '?')) i++
        while (i < tag.length && tag[i].isWhitespace()) i++
        val start = i
        while (i < tag.length && (tag[i].isLetterOrDigit() || tag[i] == '-' || tag[i] == ':')) i++
        return tag.substring(start, i).lowercase()
    }

    /**
     * 把 MHTML 归档里第一个 text/html 部分转成简体，写到 dst。
     * @return true 表示生成了转换后的文件；false 表示没找到 HTML 部分、没有需要转换的字或解析失败。
     */
    private fun convertMhtmlFile(src: File, dst: File): Boolean {
        return try {
            // ISO-8859-1 能一个字符对应一个字节，未改动的部分可以原样写回
            val raw = src.readBytes().toString(Charsets.ISO_8859_1)
            val eol = if (raw.contains("\r\n")) "\r\n" else "\n"
            val top = findHeaderBody(raw, 0, raw.length) ?: return false
            val topHeaders = raw.substring(0, top.first)
            val boundary = Regex("boundary\\s*=\\s*\"?([^\";\\r\\n]+)\"?", RegexOption.IGNORE_CASE)
                .find(topHeaders)?.groupValues?.get(1)?.trim() ?: return false
            val delimiter = "--$boundary"

            // 找所有边界行的起始位置（包括结束边界 --boundary--）
            val boundaries = ArrayList<Int>()
            var scan = 0
            while (true) {
                val idx = raw.indexOf(delimiter, scan)
                if (idx < 0) break
                val atLineStart = idx == 0 || raw[idx - 1] == '\n'
                val after = idx + delimiter.length
                val isDelimiterLine = after >= raw.length ||
                    raw[after] == '\r' || raw[after] == '\n' || raw[after] == '-'
                if (atLineStart && isDelimiterLine) boundaries.add(idx)
                scan = idx + delimiter.length
            }
            if (boundaries.size < 2) return false

            for (bi in 0 until boundaries.size - 1) {
                val partStart = lineEnd(raw, boundaries[bi])
                if (partStart < 0) continue
                val partEnd = boundaries[bi + 1]
                val split = findHeaderBody(raw, partStart, partEnd) ?: continue
                val headers = raw.substring(partStart, split.first)
                val contentType = headerValue(headers, "Content-Type") ?: ""
                if (!contentType.trim().startsWith("text/html", ignoreCase = true)) continue

                // 边界前的换行属于分隔符，正文截止到它之前
                var bodyEnd = partEnd
                if (bodyEnd >= 2 && raw.substring(bodyEnd - 2, bodyEnd) == "\r\n") bodyEnd -= 2
                else if (bodyEnd >= 1 && raw[bodyEnd - 1] == '\n') bodyEnd -= 1
                val body = raw.substring(split.second, bodyEnd)

                val encoding = headerValue(headers, "Content-Transfer-Encoding")?.lowercase() ?: ""
                val bytes = when {
                    encoding.contains("base64") ->
                        android.util.Base64.decode(
                            body.replace("\r", "").replace("\n", ""),
                            android.util.Base64.DEFAULT
                        )
                    encoding.contains("quoted-printable") -> decodeQuotedPrintable(body)
                    else -> body.toByteArray(Charsets.ISO_8859_1)
                }
                val charsetName = Regex("charset\\s*=\\s*\"?([^\";\\s]+)", RegexOption.IGNORE_CASE)
                    .find(contentType)?.groupValues?.get(1)
                val charset = try {
                    if (charsetName != null) java.nio.charset.Charset.forName(charsetName)
                    else Charsets.UTF_8
                } catch (_: Exception) {
                    Charsets.UTF_8
                }
                val html = bytes.toString(charset)
                val converted = convertHtml(html, t2sMap())
                if (converted == html) return false

                val newHeaders = rebuildHeaders(headers, eol)
                val encoded = android.util.Base64.encodeToString(
                    converted.toByteArray(charset),
                    android.util.Base64.NO_WRAP
                )
                val wrapped = encoded.chunked(76).joinToString(eol)
                val out = StringBuilder(raw.length)
                out.append(raw, 0, partStart)
                out.append(newHeaders)
                out.append(eol)
                out.append(wrapped)
                out.append(eol)
                out.append(raw, boundaries[bi + 1], raw.length)
                dst.writeBytes(out.toString().toByteArray(Charsets.ISO_8859_1))
                return true
            }
            false
        } catch (e: Exception) {
            Log.d("T2S", "convertMhtmlFile failed: ${e.message}")
            false
        }
    }

    /** 返回头部结束位置和正文开始位置。 */
    private fun findHeaderBody(s: String, from: Int, to: Int): Pair<Int, Int>? {
        var i = from
        while (i < to) {
            if (s[i] == '\n') {
                if (i + 1 < to && s[i + 1] == '\n') return i to i + 2
                if (i + 2 < to && s[i + 1] == '\r' && s[i + 2] == '\n') return i to i + 3
            }
            i++
        }
        return null
    }

    /** 边界行之后正文的起始下标；找不到换行返回 -1。 */
    private fun lineEnd(s: String, lineStart: Int): Int {
        val nl = s.indexOf('\n', lineStart)
        return if (nl < 0) -1 else nl + 1
    }

    private fun headerValue(headers: String, name: String): String? {
        // 头可能折行（续行以空格/Tab 开头），先合并成逻辑行
        val unfolded = headers.replace(Regex("\\r?\\n[ \\t]+"), " ")
        val m = Regex("(?im)^" + Regex.escape(name) + "\\s*:\\s*(.*)$").find(unfolded) ?: return null
        return m.groupValues[1].trim()
    }

    /** 头部里的传输编码改成 base64（正文会重新编码），并去掉旧的 Content-Length。 */
    private fun rebuildHeaders(headers: String, eol: String): String {
        val out = StringBuilder()
        for (line in headers.split('\n')) {
            val clean = line.removeSuffix("\r")
            val lower = clean.trim().lowercase()
            when {
                lower.isEmpty() -> {}
                lower.startsWith("content-transfer-encoding:") ->
                    out.append("Content-Transfer-Encoding: base64").append(eol)
                lower.startsWith("content-length:") -> {}
                else -> out.append(clean).append(eol)
            }
        }
        return out.toString()
    }

    /** 解码 MIME quoted-printable。 */
    private fun decodeQuotedPrintable(s: String): ByteArray {
        val out = java.io.ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '=') {
                if (i + 1 < s.length && s[i + 1] == '\n') { i += 2; continue }
                if (i + 2 < s.length && s[i + 1] == '\r' && s[i + 2] == '\n') { i += 3; continue }
                if (i + 2 < s.length) {
                    val hi = Character.digit(s[i + 1], 16)
                    val lo = Character.digit(s[i + 2], 16)
                    if (hi >= 0 && lo >= 0) {
                        out.write((hi shl 4) or lo)
                        i += 3
                        continue
                    }
                }
                out.write(c.code)
                i++
            } else {
                out.write(c.code and 0xFF)
                i++
            }
        }
        return out.toByteArray()
    }

    /**
     * 切换繁转简时，MHT 页面改用（或换回）转换后的副本重新加载。
     * @return true 表示已由这里处理，调用方不要再 reload。
     */
    private fun reloadMhtmlForT2S(webView: WebView?, enable: Boolean): Boolean {
        val url = webView?.url ?: return false
        if (!url.startsWith("file://")) return false
        val path = Uri.parse(url).path ?: return false
        if (!isMhtmlPath(path)) return false
        val current = File(path)
        return if (enable) {
            if (current.name.contains("_t2s.")) return true
            val dst = convertedFileFor(current)
            if (current.exists() && convertMhtmlFile(current, dst)) {
                webView.loadUrl(Uri.fromFile(dst).toString())
            }
            true
        } else {
            val marker = "_t2s."
            val idx = current.name.lastIndexOf(marker)
            if (idx > 0) {
                val original = File(
                    current.parentFile,
                    current.name.substring(0, idx) + "." +
                        current.name.substring(idx + marker.length)
                )
                if (original.exists()) webView.loadUrl(Uri.fromFile(original).toString())
            }
            true
        }
    }

    private fun applyT2S(webView: WebView) {
        val url = webView.url
        // MHTML 文档被 WebView 置于 sandbox，脚本不会执行；繁转简在打开文件时已预处理
        if (url != null && url.startsWith("file://") && isMhtmlPath(url)) {
            return
        }
        // 纯文本文件的内容在 <pre> 里，普通脚本会跳过 PRE，需改用不跳过 PRE 的版本
        val plainText = url != null && url.startsWith("file://") &&
            isPlainTextFile(url.substringBefore('?'), null)
        val script = if (plainText) {
            t2sPlainTextScriptCache
                ?: buildT2SScript(skipPre = false).also { t2sPlainTextScriptCache = it }
        } else {
            t2sScriptCache ?: buildT2SScript(skipPre = true).also { t2sScriptCache = it }
        }
        webView.evaluateJavascript(script, null)
    }

    private fun buildT2SScript(skipPre: Boolean = true): String {
        val dict = assets.open("t2s.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        // 遍历 DOM 文本节点替换；用 MutationObserver 处理动态新增内容;
        // 跳过 <script>/<style>/<textarea>/<input>，避免破坏脚本与用户输入。
        return """
            (function() {
              if (window.__t2sInstalled) {
                if (window.__t2sRun) window.__t2sRun();
                return;
              }
              window.__t2sInstalled = true;
              var MAP = $dict;
              function conv(text) {
                if (!text) return text;
                var out = '';
                for (var i = 0; i < text.length; ) {
                  var code = text.charCodeAt(i);
                  var ch;
                  if (code >= 0xD800 && code <= 0xDBFF && i + 1 < text.length) {
                    ch = text.substr(i, 2);
                    i += 2;
                  } else {
                    ch = text.charAt(i);
                    i += 1;
                  }
                  out += MAP[ch] || ch;
                }
                return out;
              }
              var SKIP = { SCRIPT: 1, STYLE: 1, TEXTAREA: 1, INPUT: 1, CODE: 1, PRE: ${if (skipPre) 1 else 0} };
              function walk(node) {
                if (!node) return;
                if (node.nodeType === 3) {
                  var v = node.nodeValue;
                  if (v) {
                    var c = conv(v);
                    if (c !== v) node.nodeValue = c;
                  }
                  return;
                }
                if (node.nodeType !== 1) return;
                if (SKIP[node.nodeName]) return;
                var ph = node.getAttribute && node.getAttribute('placeholder');
                if (ph) {
                  var cp = conv(ph);
                  if (cp !== ph) node.setAttribute('placeholder', cp);
                }
                var ttl = node.getAttribute && node.getAttribute('title');
                if (ttl) {
                  var ct = conv(ttl);
                  if (ct !== ttl) node.setAttribute('title', ct);
                }
                var kids = node.childNodes;
                for (var i = 0; i < kids.length; i++) walk(kids[i]);
              }
              window.__t2sRun = function() {
                if (document.body) walk(document.body);
                if (document.title) {
                  var nt = conv(document.title);
                  if (nt !== document.title) document.title = nt;
                }
              };
              window.__t2sRun();
              try {
                var mo = new MutationObserver(function(muts) {
                  for (var i = 0; i < muts.length; i++) {
                    var m = muts[i];
                    if (m.type === 'characterData') {
                      var t = m.target;
                      if (t && t.nodeType === 3) {
                        var p = t.parentNode;
                        if (!(p && SKIP[p.nodeName])) {
                          var v = t.nodeValue;
                          if (v) {
                            var c = conv(v);
                            if (c !== v) t.nodeValue = c;
                          }
                        }
                      }
                    } else if (m.addedNodes) {
                      for (var j = 0; j < m.addedNodes.length; j++) walk(m.addedNodes[j]);
                    }
                  }
                });
                mo.observe(document.documentElement || document.body, {
                  childList: true, subtree: true, characterData: true
                });
              } catch (e) {}
            })();
        """.trimIndent()
    }

    // ==================== 核心功能 ====================

    private fun loadUrl(url: String) {
        Log.d("OAuthDebug", "loadUrl called url=$url")
        if (url.isEmpty()) return
        // 主动导航到新地址时，结束本地文件原始 URI 的显示
        activeTab?.let {
            it.loadedLocalUrl = null
            it.displayUrl = null
        }
        showWebView()
        activeTab?.webView?.let { webView ->
            // 放大字体模式只针对当前页面：打开其它地址时先关闭，新页面用普通字号
            clearBigFontModeIfLeavingPage(webView, url)
            // 本地文件（file://）默认使用放大字体模式，并沿用上次的字号比例
            if (url.startsWith("file:")) activeTab?.let { enableBigFontForLocalFile(it, url) }
            // 必须在 loadUrl 之前应用：桌面 UA 只有赶在请求发出前设置，贴吧才会返回桌面版
            applyTiebaModeForUrl(webView, url)
            webView.loadUrl(url)
        }
    }

    // ==================== MHTML 保存 / 打开 ====================

    /** 将当前网页保存为 MHTML 文件 */
    private fun saveCurrentPageAsMhtml() {
        val webView = activeTab?.webView
        if (!isShowingWebView || webView == null || currentUrl == null) {
            Toast.makeText(this, "请先浏览一个网页", Toast.LENGTH_SHORT).show()
            return
        }
        val tempFile = java.io.File(cacheDir, "mhtml_${System.currentTimeMillis()}.mhtml")
        webView.saveWebArchive(tempFile.absolutePath, false) { resultPath ->
            runOnUiThread {
                if (resultPath == null) {
                    Toast.makeText(this, "保存失败", Toast.LENGTH_SHORT).show()
                    tempFile.delete()
                    return@runOnUiThread
                }
                pendingMhtmlTempFile = tempFile
                val baseName = (currentTitle?.takeIf { it.isNotBlank() } ?: "webpage")
                    .replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]"), "_")
                    .take(100)
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "multipart/related"
                    putExtra(Intent.EXTRA_TITLE, "$baseName.mhtml")
                }
                try {
                    saveMhtmlLauncher.launch(intent)
                } catch (e: Exception) {
                    pendingMhtmlTempFile = null
                    tempFile.delete()
                    Toast.makeText(this, "无法打开保存对话框", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** 选择并打开一个 MHTML 文件 */
    private fun openMhtmlFile() {
        // 不限制 MIME 类型：很多设备把 .mhtml 识别为 application/octet-stream，
        // 加白名单会导致这些文件变灰不可选，所以这里允许选择任意文件
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            openMhtmlLauncher.launch(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 打开外部传入的本地文件（content:// 或 file://）。
     * WebView 无法直接加载 content:// 的 MHTML，所以统一复制到缓存再以 file:// 加载；
     * 但地址栏显示用户传入的原始 URI，与 Chrome 的行为保持一致。
     */
    private fun openLocalUri(uri: Uri) {
        try {
            val stamp = System.currentTimeMillis()
            val displayName = resolveDisplayName(uri) ?: "file"
            val mime = if (uri.scheme == "content") contentResolver.getType(uri) else null
            val isMhtml = isMhtmlFile(displayName, mime)

            val tempFile = java.io.File(
                cacheDir, buildCacheFileName(stamp, displayName, mime, isMhtml)
            )
            contentResolver.openInputStream(uri)?.use { input ->
                tempFile.outputStream().use { input.copyTo(it) }
            } ?: run {
                Toast.makeText(this, "无法读取文件", Toast.LENGTH_SHORT).show()
                return
            }
            // MHTML 在 WebView 里是 sandbox 文档，脚本被禁用，繁转简只能预先改文件；
            // 纯文本文件交给页面加载后的 JS 转换，不需要在这里预处理
            var loadFile = tempFile
            if (t2sEnabled && (isMhtml || !isPlainTextFile(displayName, mime))) {
                val converted = convertedFileFor(tempFile)
                if (convertMhtmlFile(tempFile, converted)) loadFile = converted
            }
            showWebView()
            Log.d("T2S", "openLocalUri load=${loadFile.name} display=$uri")
            val loadedUrl = Uri.fromFile(loadFile).toString()
            activeTab?.let { tab ->
                tab.loadedLocalUrl = loadedUrl
                tab.displayUrl = uri.toString()
                // 本地文件默认使用放大字体模式，并沿用上次的字号比例
                enableBigFontForLocalFile(tab, loadedUrl)
            }
            activeTab?.webView?.loadUrl(loadedUrl)
        } catch (e: Exception) {
            Toast.makeText(this, "打开失败: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** 取原始文件名（用于缓存文件命名和地址栏显示） */
    private fun resolveDisplayName(uri: Uri): String? {
        if (uri.scheme == "content") {
            try {
                contentResolver.query(
                    uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                )?.use { cursor ->
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && cursor.moveToFirst()) {
                        cursor.getString(idx)?.takeIf { it.isNotBlank() }?.let { return it }
                    }
                }
            } catch (_: Exception) { }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun isMhtmlFile(name: String, mime: String?): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext == "mht" || ext == "mhtml" ||
            mime == "multipart/related" ||
            mime == "message/rfc822" ||
            mime == "application/x-mimearchive"
    }

    /** 缓存文件路径是否为 MHTML（.mht 或 .mhtml） */
    private fun isMhtmlPath(path: String): Boolean {
        val ext = path.substringBefore('?').substringAfterLast('.', "").lowercase()
        return ext == "mht" || ext == "mhtml"
    }

    /** 纯文本类文件（WebView 会把它渲染进 <pre>，繁转简需要不跳过 PRE 的脚本） */
    private fun isPlainTextFile(name: String, mime: String?): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext in setOf(
                "txt", "log", "md", "csv", "json", "xml",
                "js", "css", "java", "kt", "py", "c", "cpp", "h"
            )
        ) return true
        return mime?.startsWith("text/") == true
    }

    /** 预处理后的副本文件名：保留原扩展名，并加上 _t2s 标记 */
    private fun convertedFileFor(src: File): File {
        val ext = src.extension.ifEmpty { "mht" }
        return File(src.parentFile, src.nameWithoutExtension + "_t2s." + ext)
    }

    /** 缓存副本沿用原始文件名和扩展名，避免 txt 也被命名成 .mht */
    private fun buildCacheFileName(
        stamp: Long, displayName: String, mime: String?, isMhtml: Boolean
    ): String {
        // '#'、'%' 等字符在 file:// URL 中会被当作片段分隔符/转义符，导致 ERR_FILE_NOT_FOUND
        val safeName = displayName
            .replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t#%]"), "_")
            .trim()
            .take(80)
            .ifBlank { "file" }
        val base = safeName.substringBeforeLast('.', safeName).ifBlank { "file" }
        var ext = safeName.substringAfterLast('.', "")
        if (ext.isEmpty()) {
            ext = when {
                isMhtml -> "mhtml"
                mime != null -> MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: ""
                else -> ""
            }
        }
        return if (ext.isNotEmpty()) "open_${stamp}_$base.$ext" else "open_${stamp}_$base"
    }

    /** 地址栏应显示的 URL：本地文件显示原始 URI，其余显示真实 URL */
    private fun shownUrl(tab: Tab): String? {
        val display = tab.displayUrl
        return if (display != null && tab.url?.startsWith("file:") == true) display else tab.url
    }

    /**
     * 首页作为历史中的一页时，后退回到进入首页前浏览的网页。
     * @return 是否成功恢复；false 表示当前首页并不是从网页进来的
     */
    private fun restoreWebPageFromHome(): Boolean {
        val tab = activeTab ?: return false
        val url = tab.url
        if (!tab.homeOverWebPage || url == null || url == "about:blank") return false
        binding.etUrl.setText(url)
        showWebView()
        return true
    }

    private fun showWebView() {
        isShowingWebView = true
        // 已经回到网页，首页那条历史记录就消费掉了
        activeTab?.homeOverWebPage = false
        binding.webViewContainer.visibility = View.VISIBLE
        binding.scrollProgressBar.visibility = View.VISIBLE
        binding.speedDialContainer.visibility = View.GONE
        if (speedDialAdapter.hasLifted()) speedDialAdapter.clearLift()
        hideTabOverlay()
    }

    private fun showHomePage(fromWebPage: Boolean = false) {
        Log.d("OAuthDebug", "showHomePage called", Throwable())
        activeTab?.homeOverWebPage = fromWebPage
        isShowingWebView = false
        binding.webViewContainer.visibility = View.GONE
        binding.scrollProgressBar.visibility = View.GONE
        binding.scrollProgressBar.reset()
        binding.speedDialContainer.visibility = View.VISIBLE
        binding.etUrl.setText("")
        hideTabOverlay()
        // 回到首页时确保工具栏可见
        if (isToolbarHidden) showToolbar()
    }

    // 根据 WebView 当前滚动位置/内容高度刷新右侧阅读进度条
    private fun updateScrollProgressBar(webView: WebView) {
        val contentHeightPx = (webView.contentHeight * webView.scale).roundToInt()
        binding.scrollProgressBar.update(webView.scrollY, webView.height, contentHeightPx)
    }

    private fun hideToolbar() {
        if (isToolbarHidden || isToolbarAnimating) return
        isToolbarHidden = true
        isToolbarAnimating = true
        val toolbarH = binding.toolbar.height
        val bottomH = binding.bottomBar.height
        var finished = 0
        val onAnimEnd = {
            finished++
            if (finished == 2) isToolbarAnimating = false
        }
        // 通过 margin 动画平滑地释放空间，避免闪烁
        ValueAnimator.ofInt(0, toolbarH).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val value = it.animatedValue as Int
                val params = binding.toolbar.layoutParams as LinearLayout.LayoutParams
                params.topMargin = -value
                binding.toolbar.layoutParams = params
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { onAnimEnd() }
                override fun onAnimationCancel(animation: android.animation.Animator) { onAnimEnd() }
            })
            start()
        }
        ValueAnimator.ofInt(0, bottomH).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val value = it.animatedValue as Int
                val params = binding.bottomBar.layoutParams as LinearLayout.LayoutParams
                params.bottomMargin = -value
                binding.bottomBar.layoutParams = params
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { onAnimEnd() }
                override fun onAnimationCancel(animation: android.animation.Animator) { onAnimEnd() }
            })
            start()
        }
    }

    private fun showToolbar() {
        if (!isToolbarHidden || isToolbarAnimating) return
        isToolbarHidden = false
        isToolbarAnimating = true
        val toolbarParams = binding.toolbar.layoutParams as LinearLayout.LayoutParams
        val bottomParams = binding.bottomBar.layoutParams as LinearLayout.LayoutParams
        val curToolbarMargin = toolbarParams.topMargin
        val curBottomMargin = bottomParams.bottomMargin
        var finished = 0
        val onAnimEnd = {
            finished++
            if (finished == 2) isToolbarAnimating = false
        }
        ValueAnimator.ofInt(curToolbarMargin, 0).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val value = it.animatedValue as Int
                val params = binding.toolbar.layoutParams as LinearLayout.LayoutParams
                params.topMargin = value
                binding.toolbar.layoutParams = params
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { onAnimEnd() }
                override fun onAnimationCancel(animation: android.animation.Animator) { onAnimEnd() }
            })
            start()
        }
        ValueAnimator.ofInt(curBottomMargin, 0).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val value = it.animatedValue as Int
                val params = binding.bottomBar.layoutParams as LinearLayout.LayoutParams
                params.bottomMargin = value
                binding.bottomBar.layoutParams = params
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { onAnimEnd() }
                override fun onAnimationCancel(animation: android.animation.Animator) { onAnimEnd() }
            })
            start()
        }
    }

    private fun addCurrentPageToBookmark() {
        val url = currentUrl ?: return
        val title = currentTitle ?: url

        lifecycleScope.launch {
            val existing = bookmarkDao.getByUrl(url)

            // 获取所有文件夹，构建带路径的列表
            val allFolders = bookmarkDao.getAllFolders()
            val folderMap = allFolders.associateBy { it.id }

            fun buildPath(folder: Bookmark): String {
                val parts = mutableListOf(folder.title)
                var pid = folder.parentId
                while (pid != null) {
                    val parent = folderMap[pid] ?: break
                    parts.add(0, parent.title)
                    pid = parent.parentId
                }
                return parts.joinToString(" / ")
            }

            val folderNames = mutableListOf("根目录")
            val folderIds = mutableListOf<Long?>(null)
            for (f in allFolders) {
                folderNames.add(buildPath(f))
                folderIds.add(f.id)
            }

            // 已存在时用已有的标题和文件夹，否则用当前页面标题和根目录
            val editTitle = existing?.title ?: title
            val defaultFolderIndex = if (existing != null) {
                val idx = folderIds.indexOf(existing.parentId)
                if (idx >= 0) idx else 0
            } else 0

            runOnUiThread {
                showAddBookmarkDialog(editTitle, url, folderNames, folderIds, defaultFolderIndex, existing)
            }
        }
    }

    private fun showAddBookmarkDialog(
        defaultTitle: String,
        url: String,
        folderNames: List<String>,
        folderIds: List<Long?>,
        defaultFolderIndex: Int = 0,
        existingBookmark: Bookmark? = null
    ) {
        val isEdit = existingBookmark != null

        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 32, 48, 0)
        }

        val etTitle = EditText(this).apply {
            setText(defaultTitle)
            hint = "书签标题"
            selectAll()
        }
        layout.addView(etTitle)

        val tvFolderLabel = android.widget.TextView(this).apply {
            text = "保存到："
            setPadding(0, 24, 0, 8)
        }
        layout.addView(tvFolderLabel)

        var selectedIndex = defaultFolderIndex
        val btnFolder = android.widget.Button(this).apply {
            text = folderNames[selectedIndex]
            isAllCaps = false
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("选择文件夹")
                    .setItems(folderNames.toTypedArray()) { _, which ->
                        selectedIndex = which
                        text = folderNames[which]
                    }
                    .show()
            }
        }
        layout.addView(btnFolder)

        AlertDialog.Builder(this)
            .setTitle(if (isEdit) "编辑书签" else "添加书签")
            .setView(layout)
            .setPositiveButton("确认") { _, _ ->
                val finalTitle = etTitle.text.toString().trim().ifEmpty { defaultTitle }
                val parentId = folderIds[selectedIndex]
                lifecycleScope.launch {
                    if (existingBookmark != null) {
                        // 更新已有书签
                        val updated = existingBookmark.copy(title = finalTitle, parentId = parentId)
                        bookmarkDao.update(updated)
                        Toast.makeText(this@MainActivity, "书签已更新", Toast.LENGTH_SHORT).show()
                    } else {
                        // 新增书签：同一文件夹内相同标题+URL不重复添加
                        val duplicate = if (parentId != null) {
                            bookmarkDao.findDuplicate(finalTitle, url, parentId)
                        } else {
                            bookmarkDao.findDuplicateInRoot(finalTitle, url)
                        }
                        if (duplicate != null) {
                            Toast.makeText(this@MainActivity, "该书签已存在于此文件夹中", Toast.LENGTH_SHORT).show()
                        } else {
                            val maxPos = if (parentId != null) {
                                bookmarkDao.getMaxPosition(parentId) ?: -1
                            } else {
                                bookmarkDao.getMaxPositionRoot() ?: -1
                            }
                            bookmarkDao.insert(Bookmark(title = finalTitle, url = url, parentId = parentId, position = maxPos + 1))
                            Toast.makeText(this@MainActivity, R.string.bookmark_added, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun addCurrentPageToSpeedDial() {
        val url = currentUrl ?: return
        val title = currentTitle ?: url

        lifecycleScope.launch {
            val sdFolderId = app.speedDialFolderId
            val duplicate = bookmarkDao.findDuplicate(title, url, sdFolderId)
            if (duplicate != null) {
                Toast.makeText(this@MainActivity, "该网页已在快速拨号中", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val maxPos = bookmarkDao.getMaxPosition(sdFolderId) ?: -1
            bookmarkDao.insert(
                Bookmark(title = title, url = url, parentId = sdFolderId, position = maxPos + 1)
            )
            Toast.makeText(this@MainActivity, R.string.speed_dial_added, Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDeleteSpeedDial(bookmark: Bookmark) {
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle(R.string.confirm_delete)
            .setMessage(getString(R.string.confirm_delete_message, bookmark.title))
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    bookmarkDao.deleteById(bookmark.id)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }


    // ==================== 网页内搜索 ====================

    private fun setupKeyboardListener() {
        val rootView = binding.root
        rootView.viewTreeObserver.addOnGlobalLayoutListener {
            val rect = android.graphics.Rect()
            rootView.getWindowVisibleDisplayFrame(rect)
            val screenHeight = rootView.rootView.height
            val keypadHeight = screenHeight - rect.bottom
            if (keypadHeight > screenHeight * 0.15) {
                // 键盘弹出时隐藏底栏
                if (!isToolbarHidden) {
                    binding.bottomBar.visibility = View.GONE
                }
            } else {
                // 键盘收起时恢复底栏（仅在工具栏未隐藏时）
                if (!isToolbarHidden) {
                    binding.bottomBar.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun setupFindInPage() {
        binding.etFindInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                performFind()
                true
            } else false
        }

        binding.btnFindNext.setOnClickListener {
            activeTab?.webView?.findNext(true)
        }

        binding.btnFindPrev.setOnClickListener {
            activeTab?.webView?.findNext(false)
        }

        binding.btnFindClose.setOnClickListener {
            hideFindBar()
        }
    }

    private fun showFindBar() {
        binding.findBar.visibility = View.VISIBLE
        binding.etFindInput.setText("")
        binding.tvFindCount.text = ""
        binding.etFindInput.requestFocus()
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(binding.etFindInput, InputMethodManager.SHOW_IMPLICIT)

        activeTab?.webView?.setFindListener { activeMatchOrdinal, numberOfMatches, isDoneCounting ->
            if (isDoneCounting) {
                binding.tvFindCount.text = if (numberOfMatches > 0)
                    "${activeMatchOrdinal + 1}/$numberOfMatches"
                else
                    "0/0"
            }
        }
    }

    private fun hideFindBar() {
        binding.findBar.visibility = View.GONE
        activeTab?.webView?.clearMatches()
        binding.etFindInput.setText("")
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.etFindInput.windowToken, 0)
    }

    private fun performFind() {
        val query = binding.etFindInput.text.toString().trim()
        if (query.isNotEmpty()) {
            activeTab?.webView?.findAllAsync(query)
        }
    }

    // ==================== 音量键翻页 ====================

    private fun showVolumeScrollAmountDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }

        val hint = TextView(this).apply {
            text = "拖动滑块设置翻页幅度（左：一行，右：整屏）"
        }
        container.addView(hint)

        val valueLabel = TextView(this).apply {
            setPadding(0, 16, 0, 8)
        }
        container.addView(valueLabel)

        val seekBar = SeekBar(this).apply {
            max = 100
            progress = (volumeScrollRatio * 100).toInt().coerceIn(0, 100)
        }
        container.addView(seekBar)

        fun describe(progress: Int): String {
            return when {
                progress <= 0 -> "一行"
                progress >= 100 -> "整屏"
                else -> "${progress}%"
            }
        }
        valueLabel.text = "当前：" + describe(seekBar.progress)

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                valueLabel.text = "当前：" + describe(progress)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        AlertDialog.Builder(this)
            .setTitle("音量键翻页幅度")
            .setView(container)
            .setPositiveButton("确认") { _, _ ->
                volumeScrollRatio = seekBar.progress / 100f
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun computeVolumeScrollDistance(webView: WebView): Int {
        // 一行高度约 50dp；整屏 = webView.height。线性插值。
        val oneLinePx = (50 * resources.displayMetrics.density).toInt()
        val fullScreen = webView.height
        if (fullScreen <= oneLinePx) return oneLinePx
        return oneLinePx + ((fullScreen - oneLinePx) * volumeScrollRatio).toInt()
    }

    /**
     * 音量键翻页（默认路径）：交给页面自己滚。
     *
     * Why: webView.scrollBy 只能滚 WebView 自身（主文档），遇到 html/body{overflow:hidden}
     * 而由内部 div 滚动的页面（SPA、Twitter/X、各种文档站）就完全没反应。这里注入脚本让页面
     * 找出真正在滚的那个元素来滚，覆盖这类页面。
     *
     * @param dyDevicePx 位移，正数向下滚，单位是设备像素（与 webView.scrollBy 一致）
     */
    private fun scrollByVolumeKey(webView: WebView, dyDevicePx: Int) {
        // 页面 JS 的滚动单位是 CSS px，而 webView.scrollBy 用的是设备像素，必须换算，
        // 否则注入的滚动距离会放大 density 倍（density 3 的机器上滚出 3 倍远）。
        val dyCss = (dyDevicePx / resources.displayMetrics.density).roundToInt()
        webView.evaluateJavascript(volumeScrollScript.replace("__DY__", dyCss.toString())) { result ->
            // -1：页面里完全找不到可滚动容器；null：脚本没跑起来（JS 被关闭/调用失败）。
            // 两种情况下都退回原生滚动兜底，保证不会比改动前更差。
            if (result == null || result == "null" || result == "-1") {
                webView.scrollBy(0, dyDevicePx)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (volumeScrollEnabled && isShowingWebView && customView == null) {
            val webView = activeTab?.webView
            val scrollDown = when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> true
                KeyEvent.KEYCODE_VOLUME_UP -> false
                else -> null
            }
            if (webView != null && scrollDown != null) {
                val distance = computeVolumeScrollDistance(webView)
                scrollByVolumeKey(webView, if (scrollDown) distance else -distance)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        // 拦截 KeyUp 防止系统音量 UI 闪现
        if (volumeScrollEnabled && isShowingWebView && customView == null) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    // ==================== 返回键 ====================

    @Deprecated("Use OnBackPressedCallback")
    override fun onBackPressed() {
        // 全屏视频时按返回键退出全屏
        if (customView != null) {
            customViewCallback?.onCustomViewHidden()
            binding.customViewContainer.removeView(customView)
            binding.customViewContainer.visibility = View.GONE
            binding.mainContent.visibility = View.VISIBLE
            customView = null
            customViewCallback = null
            requestedOrientation = originalOrientation
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            return
        }
        if (binding.findBar.visibility == View.VISIBLE) {
            hideFindBar()
        } else if (binding.liftMenuOverlay.visibility == View.VISIBLE) {
            // 优先关闭提起菜单
            liftedAdapter?.clearLift() ?: hideLiftMenuView()
        } else if (binding.folderOverlay.visibility == View.VISIBLE) {
            // 优先关闭文件夹弹层
            closeFolderOverlay()
        } else if (speedDialAdapter.hasLifted()) {
            speedDialAdapter.clearLift()
        } else if (speedDialAdapter.batchDeleteMode) {
            speedDialAdapter.exitBatchDeleteMode()
        } else if (binding.tabOverlay.visibility == View.VISIBLE) {
            hideTabOverlay()
        } else if (!isShowingWebView && restoreWebPageFromHome()) {
            // 首页作为历史中的一页：返回键回到进入首页前浏览的网页
        } else if (isShowingWebView && activeTab?.webView?.canGoBack() == true) {
            activeTab?.webView?.goBack()
        } else if (isShowingWebView) {
            showHomePage()
        } else {
            super.onBackPressed()
        }
    }
}
