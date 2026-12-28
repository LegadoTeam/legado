package io.legado.app.ui.book.read

import android.annotation.SuppressLint
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.graphics.Rect
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.PopupWindow
import androidx.annotation.RequiresApi
import androidx.appcompat.view.SupportMenuInflater
import androidx.appcompat.view.menu.MenuBuilder
import androidx.appcompat.view.menu.MenuItemImpl
import androidx.core.view.isVisible
import io.legado.app.R
import io.legado.app.base.adapter.ItemViewHolder
import io.legado.app.base.adapter.RecyclerAdapter
import io.legado.app.constant.AppLog
import io.legado.app.databinding.ItemTextBinding
import io.legado.app.databinding.PopupActionMenuBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.ui.dict.ColorDictGeometry
import io.legado.app.ui.dict.ColorDictProtocol
import io.legado.app.utils.gone
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.printOnDebug
import io.legado.app.utils.sendToClip
import io.legado.app.utils.share
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.visible

@SuppressLint("RestrictedApi")
class TextActionMenu(private val context: Context, private val callBack: CallBack) :
    PopupWindow(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT) {

    private val binding = PopupActionMenuBinding.inflate(LayoutInflater.from(context))
    private val adapter = Adapter(context).apply {
        setHasStableIds(true)
    }
    private val menuItems: List<MenuItemImpl>
    private val visibleMenuItems = arrayListOf<MenuItemImpl>()
    private val moreMenuItems = arrayListOf<MenuItemImpl>()

    /** 选区相对窗口的坐标，供计算 ColorDict 弹窗几何；show() 时刷新。 */
    private var selStartTopY = 0
    private var selEndBottomY = 0
    private var selContentBottomY: Int? = null
    private var selAnchorScreenY = 0

    /** 当前选区对应的外部辞典弹窗几何，供外部辞典点击时使用。 */
    val externalDictGeometry: ColorDictGeometry?
        get() = computeColorDictGeometry()

    /** 设备是否安装了支持 ColorDict/GoldenDict 协议的辞典应用。 */
    val hasColorDictApps: Boolean
        get() = ColorDictProtocol.queryApps(context, loadIcons = false).isNotEmpty()

    init {
        @SuppressLint("InflateParams")
        contentView = binding.root

        isTouchable = true
        isOutsideTouchable = false
        isFocusable = false

        val myMenu = MenuBuilder(context)
        val otherMenu = MenuBuilder(context)
        SupportMenuInflater(context).inflate(R.menu.content_select_action, myMenu)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            onInitializeMenu(otherMenu)
        }
        menuItems = myMenu.visibleItems + otherMenu.visibleItems
        binding.recyclerView.adapter = adapter
        binding.recyclerViewMore.adapter = adapter
        setOnDismissListener {
            resetToPrimaryView()
        }
        binding.ivMenuMore.setOnClickListener {
            if (binding.recyclerView.isVisible) {
                binding.ivMenuMore.setImageResource(R.drawable.ic_arrow_back)
                adapter.setItems(moreMenuItems)
                binding.recyclerView.gone()
                binding.recyclerViewMore.visible()
            } else {
                resetToPrimaryView()
            }
        }
        binding.ivMenuMore.setOnLongClickListener {
            dismiss()
            callBack.onEditTextActionMenu()
            true
        }
        upMenu()
    }

    private fun resetToPrimaryView() {
        binding.ivMenuMore.setImageResource(R.drawable.ic_more_vert)
        binding.recyclerViewMore.gone()
        adapter.setItems(visibleMenuItems)
        binding.recyclerView.visible()
    }

    fun upMenu() {
        buildPartition()
        resetToPrimaryView()
        if (moreMenuItems.isEmpty()) {
            binding.ivMenuMore.gone()
        } else {
            binding.ivMenuMore.visible()
        }
    }

    private fun buildPartition() {
        // 过滤与兜底共用同一份可用列表，避免无外部辞典时「应用辞典」被兜底补回
        val availableItems = if (hasColorDictApps) {
            menuItems
        } else {
            menuItems.filterNot { it.itemId == R.id.menu_external_dict }
        }
        val itemsById = availableItems
            .filter { it.itemId != Menu.NONE }
            .associateBy { it.itemId }
        val builtInItems = TextSelectMenuItem.entries.mapNotNull { item ->
            item.menuId?.let { id -> itemsById[id]?.let { item.key to it } }
        }.toMap()
        val processTextItems = availableItems.filter {
            it.itemId == Menu.NONE && it.intent?.action == Intent.ACTION_PROCESS_TEXT
        }
        val partition = loadTextSelectMenuConfig(context).partitionItems(
            builtInItems = builtInItems,
            processTextItems = processTextItems,
            allItems = availableItems
        )
        visibleMenuItems.clear()
        visibleMenuItems.addAll(partition.bar)
        moreMenuItems.clear()
        moreMenuItems.addAll(partition.more)
    }

    fun show(
        view: View,
        windowHeight: Int,
        startX: Int,
        startTopY: Int,
        startBottomY: Int,
        endX: Int,
        endBottomY: Int,
        contentBottomY: Int? = null,
    ) {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        selAnchorScreenY = location[1]
        selStartTopY = startTopY
        selEndBottomY = endBottomY
        selContentBottomY = contentBottomY
        upMenu()
        when {
            startTopY > 500 -> {
                showAtLocation(
                    view,
                    Gravity.BOTTOM or Gravity.START,
                    startX,
                    windowHeight - startTopY
                )
            }

            endBottomY - startBottomY > 500 -> {
                showAtLocation(view, Gravity.TOP or Gravity.START, startX, startBottomY)
            }

            else -> {
                showAtLocation(view, Gravity.TOP or Gravity.START, endX, endBottomY)
            }
        }
    }

    inner class Adapter(context: Context) :
        RecyclerAdapter<MenuItemImpl, ItemTextBinding>(context) {

        override fun getItemId(position: Int): Long {
            return position.toLong()
        }

        override fun getViewBinding(parent: ViewGroup): ItemTextBinding {
            return ItemTextBinding.inflate(inflater, parent, false)
        }

        override fun convert(
            holder: ItemViewHolder,
            binding: ItemTextBinding,
            item: MenuItemImpl,
            payloads: MutableList<Any>
        ) {
            with(binding) {
                textView.text = item.title
            }
        }

        override fun registerListener(holder: ItemViewHolder, binding: ItemTextBinding) {
            holder.itemView.setOnClickListener {
                getItem(holder.layoutPosition)?.let {
                    if (!callBack.onMenuItemSelected(it.itemId)) {
                        onMenuItemSelected(it)
                    }
                }
                callBack.onMenuActionFinally()
            }
            holder.itemView.setOnLongClickListener {
                if (AppConfig.contentSelectSpeakMod == 0) {
                    AppConfig.contentSelectSpeakMod = 1
                    context.toastOnUi("切换为从选择的地方开始一直朗读")
                } else {
                    AppConfig.contentSelectSpeakMod = 0
                    context.toastOnUi("切换为朗读选择内容")
                }
                true
            }
        }
    }

    private fun onMenuItemSelected(item: MenuItemImpl) {
        when (item.itemId) {
            R.id.menu_copy -> context.sendToClip(callBack.selectedText)
            R.id.menu_share_str -> context.share(callBack.selectedText)
            R.id.menu_browser -> {
                kotlin.runCatching {
                    val intent = if (callBack.selectedText.isAbsUrl()) {
                        Intent(Intent.ACTION_VIEW).apply {
                            data = Uri.parse(callBack.selectedText)
                        }
                    } else {
                        Intent(Intent.ACTION_WEB_SEARCH).apply {
                            putExtra(SearchManager.QUERY, callBack.selectedText)
                        }
                    }
                    context.startActivity(intent)
                }.onFailure {
                    it.printOnDebug()
                    context.toastOnUi(it.localizedMessage ?: "ERROR")
                }
            }

            else -> item.intent?.let {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    kotlin.runCatching {
                        it.putExtra(Intent.EXTRA_PROCESS_TEXT, callBack.selectedText)
                        context.startActivity(it)
                    }.onFailure { e ->
                        AppLog.put("执行文本菜单操作出错\n$e", e, true)
                    }
                }
            }
        }
    }

    /** 按选区位置换算 ColorDict 弹窗几何：选区在下半屏则窗口贴顶部，反之贴底部。 */
    private fun computeColorDictGeometry(): ColorDictGeometry? {
        val area = displayUsableBounds()
        val screenHeight = area.height()
        val screenWidth = area.width()
        if (screenHeight <= 0 || screenWidth <= 0) return null
        val wordTop = (selAnchorScreenY - area.top).coerceIn(0, screenHeight)
        val bodyBottomY = selContentBottomY ?: selEndBottomY
        val wordBottom = (selAnchorScreenY + (bodyBottomY - selStartTopY) - area.top)
            .coerceIn(wordTop, screenHeight)
        val centerY = (wordTop + wordBottom) / 2
        return if (centerY >= screenHeight / 2) {
            ColorDictGeometry(
                gravity = Gravity.TOP,
                height = wordTop.coerceAtLeast(1),
                width = screenWidth,
            )
        } else {
            ColorDictGeometry(
                gravity = Gravity.BOTTOM,
                height = (screenHeight - wordBottom).coerceAtLeast(1),
                width = screenWidth,
            )
        }
    }

    private fun displayUsableBounds(): Rect {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.maximumWindowMetrics
            val bounds = metrics.bounds
            val insets = metrics.windowInsets.getInsets(WindowInsets.Type.systemBars())
            return Rect(
                bounds.left + insets.left,
                bounds.top + insets.top,
                bounds.right - insets.right,
                bounds.bottom - insets.bottom,
            )
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        return Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun createProcessTextIntent(): Intent {
        return Intent()
            .setAction(Intent.ACTION_PROCESS_TEXT)
            .setType("text/plain")
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun getSupportedActivities(): List<ResolveInfo> {
        return context.packageManager
            .queryIntentActivities(createProcessTextIntent(), 0)
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun createProcessTextIntentForResolveInfo(info: ResolveInfo): Intent {
        return createProcessTextIntent()
            .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false)
            .setClassName(info.activityInfo.packageName, info.activityInfo.name)
    }

    /**
     * Start with a menu Item order value that is high enough
     * so that your "PROCESS_TEXT" menu items appear after the
     * standard selection menu items like Cut, Copy, Paste.
     */
    @RequiresApi(Build.VERSION_CODES.M)
    private fun onInitializeMenu(menu: Menu) {
        kotlin.runCatching {
            var menuItemOrder = 100
            for (resolveInfo in getSupportedActivities()) {
                menu.add(
                    Menu.NONE, Menu.NONE,
                    menuItemOrder++, resolveInfo.loadLabel(context.packageManager)
                ).intent = createProcessTextIntentForResolveInfo(resolveInfo)
            }
        }.onFailure {
            context.toastOnUi("获取文字操作菜单出错:${it.localizedMessage}")
        }
    }

    interface CallBack {
        val selectedText: String

        fun onMenuItemSelected(itemId: Int): Boolean

        fun onMenuActionFinally()

        fun onEditTextActionMenu()
    }
}
