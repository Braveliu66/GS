package com.shijing.capture

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.InputFilter
import android.text.TextUtils
import android.util.LruCache
import android.view.*
import android.widget.*
import org.opencv.android.OpenCVLoader
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.max

@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class MainActivity : Activity() {
    private lateinit var store: Projects
    private lateinit var shell: FrameLayout
    private val disk = Executors.newSingleThreadExecutor()
    private val preview = Executors.newSingleThreadExecutor()
    private val thumbnails = Executors.newSingleThreadExecutor()
    private val network = Executors.newSingleThreadExecutor()
    private var delivery: Delivery? = null
    private var exchange: Future<*>? = null
    private var pendingModel: OutputType? = null
    private var player: android.webkit.WebView? = null
    private var importedModel: File? = null
    private var scanning = false
    private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private var task: Future<*>? = null
    private var rig: CameraRig? = null
    private var selected: String? = null
    private var pendingExport: String? = null
    private var restartCamera: String? = null
    private var back: () -> Unit = { finish() }
    private var visible = false
    @Volatile private var epoch = 0

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        store = Projects(File(filesDir, "sessions"))
        shell = FrameLayout(this).apply {
            setBackgroundColor(INK)
            setOnApplyWindowInsetsListener { v, insets ->
                val edge = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(edge.left, edge.top, edge.right, edge.bottom)
                insets
            }
        }
        setContentView(shell)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(0) { back() }
        pendingExport = state?.getString("export")
        val restored = state?.getString("selected")
        if (restored != null) project(restored) else home()
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putString("selected", selected)
        out.putString("export", pendingExport)
        super.onSaveInstanceState(out)
    }

    override fun onResume() {
        super.onResume()
        visible = true
        player?.onResume()
        restartCamera?.let { id ->
            restartCamera = null
            if (selected == id) {
                if (scanning) scan(id) else capture(id)
            }
        }
    }

    override fun onPause() {
        visible = false
        player?.onPause()
        if (rig != null) {
            restartCamera = selected
            closeCamera()
        }
        super.onPause()
    }

    override fun onDestroy() {
        epoch++
        closeCamera()
        closePlayer()
        task?.cancel(true)
        exchange?.cancel(true)
        delivery?.let { session -> network.execute { session.forget() } }
        network.shutdown()
        preview.shutdownNow()
        thumbnails.shutdownNow()
        disk.shutdown()
        super.onDestroy()
    }

    private fun closeCamera() {
        rig?.close()
        rig = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun show(id: String?, view: View, previous: () -> Unit): Int {
        epoch++
        closeCamera()
        closePlayer()
        restartCamera = null
        task?.cancel(true)
        task = null
        exchange?.cancel(true)
        exchange = null
        scanning = false
        selected = id
        back = previous
        shell.removeAllViews()
        shell.addView(view, FrameLayout.LayoutParams(FILL, FILL))
        return epoch
    }

    private fun ui(page: Int, action: () -> Unit) {
        runOnUiThread { if (!isDestroyed && !isFinishing && page == epoch) action() }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private fun <T> io(page: Int = epoch, read: () -> T, success: (T) -> Unit) {
        if (disk.isShutdown) return
        disk.execute {
            try {
                val data = read()
                ui(page) { success(data) }
            } catch (e: Exception) {
                ui(page) {
                    toast(e.localizedMessage ?: "读取失败，请检查存储空间")
                    if (rig != null) rig?.automatic = false else home()
                }
            }
        }
    }

    private fun content() = stack().apply { setPadding(dp(20), dp(10), dp(20), dp(16)) }

    private fun title(text: String, leave: () -> Unit) = stack(true).apply {
        place(button("‹ 返回", INK, MINT, leave), WRAP)
        place(label(text, 20, PAPER, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, 0, WRAP, 1f, start = 8)
    }

    private fun home() {
        val list = content()
        val scroll = ScrollView(this).apply { addView(list); isVerticalScrollBarEnabled = false }
        val page = show(null, scroll) { finish() }
        list.place(stack(true).apply {
            place(label("拾景", 34, PAPER, true), 0, WRAP, 1f)
            place(label("仅保存在本机", 13, MINT), WRAP)
        }, top = 12)
        list.place(label("留住一个物件，或一处想重返的空间。", 14, MUTED), top = 9)
        fun card(mode: Mode, heading: String, description: String, color: Int) {
            list.place(stack(true).apply {
                setPadding(dp(20), dp(16), dp(10), dp(16))
                place(stack().apply {
                    place(label(heading, 23, color, true))
                    place(label(description, 14, PAPER), top = 9)
                }, 0, WRAP, 1f)
                place(Diagram(this@MainActivity, mode == Mode.SPACE), dp(86), dp(88))
                tap(if (mode == Mode.OBJECT) 0xff1b3935.toInt() else 0xff352f29.toInt(), 24) {
                    if (!isEnabled) return@tap
                    isEnabled = false
                    val name = mode.title + " · " + SimpleDateFormat("MM月dd日 HH时mm分", Locale.CHINA).format(Date())
                    io(page, { store.create(name, mode) }) { capture(it.id) }
                }
            }, top = if (mode == Mode.OBJECT) 26 else 12)
        }
        card(Mode.OBJECT, "拍物件  ›", "物件不动，绕着它拍", MINT)
        card(Mode.SPACE, "记空间  ›", "缓慢侧移，带上转角", AMBER)
        list.place(button("打开本机 SOG 作品", PANEL2, MINT) { chooseSog() }, top = 12)
        val heading = label("本地项目", 19, PAPER, true)
        list.place(heading, top = 30)
        disk.execute {
            var broken = 0
            val albums = store.albums { broken++ }
            ui(page) {
                if (broken > 0) list.place(label("有 $broken 个项目索引异常，原片未删除。", 14, AMBER), top = 14)
                if (albums.isEmpty()) {
                    list.place(label("还没有作品。选一种方式开始拍摄，之后可在这里补拍、检查点云和导出原片。", 15, MUTED).apply {
                        setPadding(dp(18), dp(20), dp(18), dp(20))
                        background = shape(PANEL)
                    }, top = 14)
                } else {
                    heading.text = "本地项目   ${albums.size}"
                    albums.forEach { album ->
                        list.place(stack(true).apply {
                            setPadding(dp(10), dp(10), dp(14), dp(10))
                            val first = album.shots.firstOrNull()
                            if (first == null) {
                                place(Diagram(this@MainActivity, album.mode == Mode.SPACE), dp(62), dp(62))
                            } else {
                                val thumb = ImageView(this@MainActivity)
                                thumbnail(thumb, album, first, page)
                                place(thumb, dp(62), dp(62))
                            }
                            place(stack().apply {
                                place(label(album.name, 16, PAPER, true).apply {
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                })
                                place(label("${album.mode.title}  ·  ${album.shots.size} 张  ·  ${album.details} 张特写", 13, MUTED), top = 6)
                            }, 0, WRAP, 1f, start = 13)
                            place(label("›", 24, MUTED), WRAP)
                            tap { project(album.id) }
                        }, top = 12)
                    }
                }
            }
        }
    }

    private fun thumbnail(view: ImageView, album: Album, shot: Shot, page: Int) {
        view.tag = shot.path
        view.background = shape(PANEL2, 10)
        view.clipToOutline = true
        view.scaleType = ImageView.ScaleType.CENTER_CROP
        view.setImageBitmap(null)
        cache.get(shot.digest)?.let { view.setImageBitmap(it); return }
        thumbnails.execute {
            if (epoch != page) return@execute
            val result = runCatching { decode(album.file(shot), 320) }.getOrNull() ?: return@execute
            cache.put(shot.digest, result)
            ui(page) { if (view.tag == shot.path) view.setImageBitmap(result) }
        }
    }

    private fun project(id: String) {
        val body = content()
        val page = show(id, body) { home() }
        body.place(title("项目", ::home))
        io(page, { store.open(id) }) { album ->
            body.place(stack(true).apply {
                place(label(album.name, 21, PAPER, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END },
                    0, WRAP, 1f)
                place(button("改名", INK, MINT) { rename(album) }, WRAP)
            }, top = 7)
            val mb = album.shots.sumOf { it.size } / 1_048_576.0
            body.place(label("${album.mode.title}   ·   ${album.shots.size} 张原片   ·   ${album.details} 张特写   ·   %.1f MB".format(mb), 13, MUTED), top = 4)
            body.place(stack(true).apply {
                place(button(if (album.shots.isEmpty()) "开始拍摄" else "继续补拍", MINT, INK) { capture(id) }, 0, WRAP, 1f)
                if (album.shots.isNotEmpty()) {
                    place(button("检查点云") { survey(album) }, 0, WRAP, 1f, start = 10)
                }
            }, top = 19)
            if (LocalModel.available(album)) {
                body.place(button("查看上次下载的作品", PANEL2, MINT) { loadForViewer(album) }, top = 10)
            }
            if (album.shots.isEmpty()) {
                body.place(label("尚未保存照片。开始拍摄后，原片会自动保存在这里。", 15, MUTED), top = 24)
                return@io
            }
            val grid = GridView(this).apply {
                numColumns = 3
                verticalSpacing = dp(6)
                horizontalSpacing = dp(6)
                stretchMode = GridView.STRETCH_COLUMN_WIDTH
                isVerticalScrollBarEnabled = false
                adapter = object : BaseAdapter() {
                    override fun getCount() = album.shots.size
                    override fun getItem(i: Int) = album.shots[i]
                    override fun getItemId(i: Int) = i.toLong()
                    override fun getView(i: Int, reused: View?, parent: ViewGroup): View {
                        val shot = getItem(i)
                        val tile = reused as? FrameLayout ?: FrameLayout(this@MainActivity).apply {
                            layoutParams = AbsListView.LayoutParams(FILL, max(dp(90), (parent.width - dp(12)) / 3))
                            addView(ImageView(context), FrameLayout.LayoutParams(FILL, FILL))
                            addView(label("", 11, PAPER, true).apply {
                                setPadding(dp(6), dp(3), dp(6), dp(3))
                                background = shape(0xb0202927.toInt(), 8)
                            }, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.START or Gravity.BOTTOM).apply {
                                setMargins(dp(5), 0, 0, dp(5))
                            })
                        }
                        thumbnail(tile.getChildAt(0) as ImageView, album, shot, page)
                        (tile.getChildAt(1) as TextView).text = if (shot.detail) "${i+1}  特写" else "${i+1}"
                        return tile
                    }
                }
                setOnItemClickListener { _, _, position, _ -> inspect(album, position) }
            }
            body.place(grid, FILL, 0, 1f, top = 14)
            body.place(stack(true).apply {
                val session = delivery?.takeIf { it.album.id == album.id }
                place(button(if (session != null) "电脑传输" else "扫码传电脑", PANEL2, MINT) {
                    if (session == null) scan(album.id) else transfer(session)
                }, 0, WRAP, 1f)
                place(button("导出 ZIP", PANEL, PAPER) { export(album) }, 0, WRAP, 1f, start = 10)
            }, top = 12)
            body.place(label("局域网传输，或将 ZIP 通过 USB 复制到电脑。", 12, MUTED), top = 8)
        }
    }

    private fun rename(album: Album) {
        val edit = EditText(this).apply {
            setText(album.name)
            isSingleLine = true
            selectAll()
            filters = arrayOf(InputFilter.LengthFilter(48))
        }
        AlertDialog.Builder(this).setTitle("修改项目名").setView(edit)
            .setNegativeButton("取消", null).setPositiveButton("保存") { _, _ ->
                val value = edit.text.toString().trim()
                if (value.isBlank()) toast("项目名不能为空")
                else io(read = { store.rename(album.id, value) }) { project(album.id) }
            }.show()
    }

    private fun inspect(album: Album, index: Int) {
        val shot = album.shots[index]
        val body = content()
        val page = show(album.id, body) { project(album.id) }
        val role = if (shot.detail) "特写" else "原片"
        body.place(title("$role   ${index + 1} / ${album.shots.size}") { project(album.id) })
        val image = PhotoView(this)
        body.place(image, FILL, 0, 1f)
        val note = label("正在读取…", 13, MUTED)
        body.place(note, top = 9)
        thumbnails.execute {
            val result = runCatching { decode(album.file(shot), 2560) }.getOrNull()
            ui(page) {
                image.setImageBitmap(result)
                note.text = if (result == null) "原片无法读取" else "双指缩放查看 · 导出时保留完整分辨率"
            }
        }
        body.place(stack(true).apply {
            if (index > 0) place(button("上一张") { inspect(album, index-1) }, 0, WRAP, 1f)
            place(button("移除", INK, AMBER) {
                AlertDialog.Builder(this@MainActivity).setTitle("移除第 ${index + 1} 张？")
                    .setMessage("将删除手机项目内的这一张原片。已导出的副本不受影响。")
                    .setNegativeButton("保留", null).setPositiveButton("删除原片") { _, _ ->
                        io(page, { store.remove(album.id, shot.path) }) { project(album.id) }
                    }.show()
            }, WRAP)
            if (index < album.shots.lastIndex) place(button("下一张") { inspect(album, index+1) }, 0, WRAP, 1f)
        }, top = 14)
    }

    private fun export(album: Album) {
        pendingExport = album.id
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                type = "application/zip"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                putExtra(Intent.EXTRA_TITLE, "拾景-${album.id.take(8)}.zip")
            }, 12)
        } catch (_: android.content.ActivityNotFoundException) {
            pendingExport = null
            toast("没有找到本机文件选择器")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 15) {
            if (resultCode != RESULT_OK) return
            val uri = data?.data
            if (uri?.scheme == "content") loadForViewer(null, uri)
            else toast("请选择本机的 SOG 文件")
            return
        }
        if (requestCode == 14) {
            val type = pendingModel ?: return
            pendingModel = null
            val session = delivery ?: return
            val file = data?.data ?: return
            if (resultCode == RESULT_OK) download(session, type, file)
            return
        }
        if (requestCode != 12) return
        val id = pendingExport ?: return
        pendingExport = null
        val uri = data?.data ?: return
        if (resultCode == RESULT_OK) writeArchive(id, uri)
    }

    private fun writeArchive(id: String, uri: Uri) {
        val body = content().apply { gravity = Gravity.CENTER }
        val page = show(id, body) { toast("正在写入，请稍候") }
        val progress = label("正在校验原片…", 17, MINT)
        body.place(progress, WRAP)
        val meter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        body.place(meter, top = 18)
        disk.execute {
            val saved = runCatching {
                val out = contentResolver.openOutputStream(uri, "wt") ?: error("无法创建文件")
                store.export(id, out) { n, total ->
                    ui(page) {
                        progress.text = "正在导出  $n / $total"
                        meter.max = total
                        meter.progress = n
                    }
                }
            }
            ui(page) {
                project(id)
                toast(if (saved.isSuccess) "已导出完整素材包"
                    else "导出失败，请勿使用未完成的 ZIP。${saved.exceptionOrNull()?.localizedMessage.orEmpty()}")
            }
        }
    }

    private fun capture(id: String) {
        selected = id
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 11)
            return
        }
        val body = content()
        val page = show(id, body) { project(id) }
        io(page, { store.open(id) }) { album ->
            if (visible) showCamera(album, body, page) else restartCamera = id
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code != 11 && code != 13) return
        val id = selected ?: return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            if (code == 13) scan(id) else capture(id)
        }
        else {
            project(id)
            toast("请在系统设置允许相机权限。已有照片仍可查看和导出。")
        }
    }

    private fun showCamera(album: Album, body: LinearLayout, page: Int) {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        var current = album
        var leaving = false
        val count = label("${album.shots.size} 张", 19, MINT, true)
        val size = label("正在打开主摄…", 13, MUTED)
        val hint = label("请保持主体静止", 17, PAPER, true).apply { gravity = Gravity.CENTER }
        val box = PreviewBox(this)
        val prompt = if (album.mode == Mode.OBJECT) "绕物件缓慢走动，尽量让主体居中" else "侧移拍摄，经过门口时保留两侧画面"
        val guidance = label(prompt, 13, MUTED).apply { gravity = Gravity.CENTER }
        lateinit var auto: TextView
        fun pause() {
            rig?.automatic = false
            auto.text = "自动采集"
            auto.setTextColor(MINT)
        }
        fun leave() {
            if (leaving) return
            leaving = true
            pause()
            hint.text = "正在保存…"
            val done = {
                io(page, { store.open(album.id) }) {
                    if (it.shots.count { s -> !s.detail } >= 2) survey(it) else project(album.id)
                }
            }
            rig?.finish(done) ?: done()
        }
        back = { leave() }
        body.place(stack(true).apply {
            place(count, WRAP)
            place(size, 0, WRAP, 1f, start = 12)
            place(button("完成", INK, MINT) { leave() }, WRAP)
        })
        body.place(box, FILL, 0, 1f, top = 8)
        body.place(hint, h = dp(48), top = 5)
        body.place(guidance)
        val shutter = button("拍一张", MINT, INK) {
            if (!leaving) rig?.manual(false)
        }
        val detail = button("拍特写", PANEL, AMBER) {
            if (!leaving) {
                pause()
                rig?.manual(true)
                guidance.text = "特写单独保存。离开时拍几张过渡画面。"
            }
        }
        auto = button("自动采集", PANEL, MINT) {
            val active = rig ?: return@button
            if (leaving) return@button
            if (active.automatic) pause() else {
                active.automatic = true
                auto.text = "暂停采集"
                auto.setTextColor(AMBER)
                guidance.text = prompt
            }
        }
        body.place(stack(true).apply {
            place(auto, 0, dp(58), 1f)
            place(shutter, 0, dp(58), 1f, start = 8)
            place(detail, 0, dp(58), 1f, start = 8)
        }, top = 17)
        fun controls(ready: Boolean) {
            for (button in listOf(auto, shutter, detail)) {
                button.isEnabled = ready
                button.alpha = if (ready) 1f else 0.4f
            }
        }
        controls(false)
        box.texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
                if (page != epoch) return
                if (!visible) { restartCamera = album.id; return }
                val nextRig = CameraRig(this@MainActivity, surface,
                    onLayout = { ratio -> ui(page) { box.aspect = ratio } },
                    onReady = { desc -> ui(page) {
                        size.text = desc
                        hint.text = "就绪 · 轻触拍摄或开启自动采集"
                        controls(true)
                        if (desc.endsWith("仅手动")) { auto.isEnabled = false; auto.alpha = 0.4f }
                    } },
                    onHint = { advice -> ui(page) {
                        if (!leaving) {
                            val ready = advice == Advice.READY
                            hint.setTextColor(if (ready) MINT else PAPER)
                            hint.text = if (ready && rig?.automatic == true) "正在采集 · 缓慢移动" else advice.prompt
                        }
                    } },
                    onPhoto = { bytes, isDetail, meta, time ->
                        io(page, { store.save(album.id, bytes, isDetail, meta, time) }) {
                            current = it
                            count.text = "${current.shots.size} 张"
                            count.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            size.text = if (isDetail) "已保存特写" else "已保存 · 特写 ${current.details} 张"
                        }
                    },
                    onError = { message -> ui(page) {
                        pause()
                        leaving = false
                        guidance.text = message
                        toast(message)
                    } })
                rig = nextRig
                nextRig.start()
            }
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                if (page == epoch) closeCamera()
                return true
            }
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) = Unit
        }
    }

    private fun scan(id: String) {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 13)
            return
        }
        val prior = delivery
        if (prior != null) {
            AlertDialog.Builder(this).setTitle("结束上一次手机传输？")
                .setMessage("手机将忘记「${prior.album.name}」的会话与续传信息。原片和电脑上的项目保留。如需撤销授权，请在电脑上关闭配对。")
                .setNegativeButton("保留", null).setPositiveButton("结束并扫码") { _, _ ->
                    delivery = null
                    network.execute { prior.forget() }
                    scan(id)
                }.show()
            return
        }
        val body = content()
        val page = show(id, body) { project(id) }
        scanning = true
        body.place(title("连接电脑") { project(id) })
        body.place(label("打开自己的拾景工作台，扫描电脑显示的局域网配对码。", 16, PAPER), top = 14)
        val camera = PreviewBox(this)
        body.place(camera, FILL, 0, 1f, top = 16)
        val note = label("正在打开相机…", 14, MINT)
        body.place(note, top = 14)
        body.place(button("返回项目，用 ZIP 传输") { project(id) }, top = 14)
        var found = false
        camera.texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
                if (page != epoch) return
                if (!visible) { restartCamera = id; return }
                val next = CameraRig(this@MainActivity, surface,
                    onLayout = { ratio -> ui(page) { camera.aspect = ratio } },
                    onReady = { ui(page) { note.text = "对准二维码，扫码画面不会保存。" } },
                    onHint = {}, onPhoto = { _,_,_,_ -> },
                    onError = { reason -> ui(page) { note.text = reason } },
                    onCode = { text -> ui(page) {
                        if (found) return@ui
                        val code = runCatching { PairCode.parse(text) }.getOrNull()
                        if (code == null) {
                            note.text = "这不是有效的拾景局域网配对码。"
                            return@ui
                        }
                        found = true
                        closeCamera()
                        io(page, { store.open(id) }) { album ->
                            val session = Delivery(album, code, cacheDir)
                            delivery = session
                            transfer(session)
                        }
                    } })
                rig = next
                next.start()
            }
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                if (page == epoch) closeCamera()
                return true
            }
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) = Unit
        }
    }

    private fun transfer(session: Delivery) {
        val album = session.album
        val body = content()
        val page = show(album.id, ScrollView(this).apply { addView(body) }) { project(album.id) }
        body.place(title("传到电脑") { project(album.id) })
        body.place(label(album.name, 24, PAPER, true), top = 28)
        val mb = album.shots.sumOf { it.size } / 1048576.0
        body.place(label("${album.shots.size} 张原片，含 ${album.details} 张特写   ·   %.1f MB".format(mb), 14, MUTED), top = 8)
        body.place(stack().apply {
            setPadding(dp(17), dp(17), dp(17), dp(17))
            background = shape(PANEL)
            place(label(session.host, 20, MINT, true))
            place(label("证书指纹前 12 位   ${session.pin}", 13, MUTED), top = 10)
        }, top = 20)
        val state = label("请确认这是你的电脑。继续后将发送上面的项目，并在电脑上开始处理。", 16)
        val actions = stack()
        body.place(state, top = 24)
        body.place(actions, top = 16)
        body.place(label("仅本次工作台会话有效。网络中断时可继续。关闭应用进程或在电脑上撤销配对后需重新扫码。", 13, MUTED), top = 18)
        val reset = button("重新扫码", INK, AMBER) { scan(album.id) }
        body.place(reset, top = 12)
        var busy = false

        fun display(status: RemoteState) {
            state.text = buildString {
                append(status.stage.ifBlank { status.status })
                if (status.error.isNotEmpty()) append("\n${status.error}")
            }
            actions.removeAllViews()
            if (status.model) {
                actions.place(button("下载并查看", MINT, INK) { loadForViewer(album, session = session, status = status) })
                actions.place(label("在本项目中保留最近一次下载的作品，可随时离线查看。", 13, MUTED), top = 8)
                actions.place(button("另存压缩模型 SOG") { chooseModel(OutputType.SOG) }, top = 10)
            }
            if (status.ply) actions.place(button("保存完整模型 PLY") { chooseModel(OutputType.PLY) }, top = 10)
        }
        fun update(send: Boolean) {
            if (busy || page != epoch) return
            busy = true
            actions.removeAllViews()
            reset.isEnabled = false
            state.text = if (send) "正在连接自己的电脑…" else "读取电脑状态…"
            exchange = network.submit {
                try {
                    val status = if (send) session.send(store) { msg -> ui(page) { state.text = msg } }
                        else session.refresh()
                    ui(page) {
                        reset.isEnabled = true
                        busy = false
                        display(status)
                        actions.place(button("刷新状态") { update(false) }, top = 10)
                        if (status.status in setOf("queued", "running", "imported")) {
                            val current = exchange
                            shell.postDelayed({
                                if (page == epoch && visible && exchange === current && pendingModel == null) update(false)
                            }, 4500)
                        }
                    }
                } catch (e: Exception) {
                    ui(page) {
                        busy = false
                        reset.isEnabled = true
                        state.text = Delivery.explain(e)
                        actions.place(button(if (send) "重试传输" else "重新查询", MINT, INK) { update(send) })
                    }
                }
            }
        }
        if (session.lastState != null) update(false)
        else {
            if (session.attempted) state.text = "上一次发送尚未确认完成。继续将使用同一份素材包。"
            actions.place(button(if (session.attempted) "继续传输" else "确认并发送本项目", MINT, INK) { update(true) })
            io(page, { store.open(album.id) }) { recent ->
                if (!busy && session.stale(recent)) {
                    state.text = "原片或项目名已变更，请重新扫码发送最新项目。"
                    actions.removeAllViews()
                }
            }
        }
    }

    private fun chooseModel(type: OutputType) {
        pendingModel = type
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                this.type = "application/octet-stream"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                putExtra(Intent.EXTRA_TITLE, "拾景-${delivery?.album?.id?.take(8)}.${type.extension}")
            }, 14)
        } catch (_: android.content.ActivityNotFoundException) {
            pendingModel = null
            toast("没有找到本机文件选择器")
        }
    }

    private fun download(session: Delivery, type: OutputType, destination: Uri) {
        val body = content().apply { gravity = Gravity.CENTER }
        val page = show(session.album.id, body) { toast("正在保存模型…") }
        val progress = label("连接电脑…", 17, MINT, true)
        body.place(progress, WRAP)
        exchange = network.submit {
            val message = try {
                val output = contentResolver.openOutputStream(destination, "wt") ?: error("无法写入目标文件")
                session.download(type, output) { done, total ->
                    ui(page) {
                        progress.text = if (total > 0) "接收模型  ${100 * done / total}%"
                            else "接收模型  %.1f MB".format(done / 1048576.0)
                    }
                }
                "模型已存到所选位置"
            } catch (e: Exception) {
                "下载未完成，请勿使用部分文件。${Delivery.explain(e)}"
            }
            ui(page) {
                transfer(session)
                toast(message)
            }
        }
    }

    private fun chooseSog() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "*/*"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            }, 15)
        } catch (_: android.content.ActivityNotFoundException) {
            toast("没有找到本机文件选择器")
        }
    }

    private fun closePlayer() {
        player?.let { browser ->
            player = null
            (browser.parent as? ViewGroup)?.removeView(browser)
            browser.destroy()
        }
        importedModel?.delete()
        importedModel = null
    }

    private fun loadForViewer(album: Album?, uri: Uri? = null,
                              session: Delivery? = null, status: RemoteState? = null) {
        val leave = { if (album == null) home() else project(album.id) }
        val body = content().apply { gravity = Gravity.CENTER }
        val page = show(album?.id, body, leave)
        val progress = label(if (session != null) "正在下载作品…" else "读取本机作品…", 17, MINT, true)
        body.place(progress, WRAP)
        body.place(button("取消", INK, MUTED, leave), WRAP, top = 18)
        val worker = if (session == null) preview else network
        val loading = worker.submit {
            try {
                val model = when {
                    uri != null -> LocalModel.readDocument(cacheDir,
                        contentResolver.openInputStream(uri) ?: error("无法读取作品"))
                    session != null -> LocalModel.receive(session, checkNotNull(status)) { done, total ->
                        ui(page) {
                            progress.text = if (total > 0) "接收作品  ${100 * done / total}%"
                                else "接收作品  %.1f MB".format(done / 1048576.0)
                        }
                    }
                    else -> LocalModel.open(checkNotNull(album))
                }
                runOnUiThread {
                    if (isDestroyed || isFinishing || page != epoch) {
                        if (uri != null) model.source.delete()
                        return@runOnUiThread
                    }
                    progress.text = "作品已就绪"
                    val choice = AlertDialog.Builder(this)
                        .setTitle("在本机查看 · %.1f 万个高斯点".format(model.points / 10000.0))
                        .setMessage("压缩模型的细节可能有偏差，请结合原片核实。查看需要 WebGL 2 和较多内存，大模型可能卡顿或退出。")
                        .setNegativeButton("返回") { _, _ -> leave() }
                        .setOnCancelListener { leave() }
                    fun start(mode: Mode) {
                        importedModel = null // Transfer file ownership from this prompt to the viewer.
                        displayModel(model, mode, album, leave)
                    }
                    if (album == null) {
                        importedModel = model.source
                        choice.setPositiveButton("看物件") { _, _ -> start(Mode.OBJECT) }
                            .setNeutralButton("逛空间") { _, _ -> start(Mode.SPACE) }
                    } else {
                        choice.setPositiveButton("开始查看") { _, _ -> start(album.mode) }
                    }
                    choice.show()
                }
            } catch (e: Exception) {
                ui(page) {
                    leave()
                    toast(if (session != null) Delivery.explain(e)
                        else "无法打开作品，请选择完整的 SOG v2 文件（最大 256 MiB）")
                }
            }
        }
        if (session == null) task = loading else exchange = loading
    }

    private fun displayModel(model: LocalModel, mode: Mode, album: Album?, leave: () -> Unit) {
        val body = stack()
        show(album?.id, body, leave)
        if (album == null) importedModel = model.source
        body.place(title(album?.name ?: "本机作品", leave))
        try {
            val browser = mobilePlayer(model, mode) { failed ->
                if (player === failed) {
                    leave()
                    toast("无法继续渲染。可关闭其他应用重试，或改用电脑查看。")
                }
            }
            player = browser
            body.place(browser, FILL, 0, 1f)
        } catch (_: Exception) {
            leave()
            toast("无法启动系统 WebView，请确认已安装并更新。")
        }
    }

    private fun survey(album: Album) {
        val normal = album.shots.withIndex().filterNot { it.value.detail }
        if (normal.size < 2) { toast("至少需要两张有重叠的普通照片"); return }
        val body = content()
        val page = show(album.id, body) { project(album.id) }
        body.place(title("现场点云") { project(album.id) })
        val stage = FrameLayout(this).apply { background = shape(0xff071113.toInt(), 20); clipToOutline = true }
        body.place(stage, FILL, 0, 1f, top = 10)
        val status = label("正在提取特征…", 15, MINT, true).apply { gravity = Gravity.CENTER }
        stage.addView(status, FrameLayout.LayoutParams(FILL, FILL))
        val caption = label("仅处理普通照片，原片与特写完整保留。", 13, MUTED)
        body.place(caption, top = 16)
        val message = label("可随时返回项目。", 15, PAPER)
        body.place(message, top = 11)
        val actions = stack(true)
        body.place(actions, top = 15)
        fun actionsDone() {
            actions.removeAllViews()
            actions.place(button("补拍", MINT, INK) { capture(album.id) }, 0, WRAP, 1f)
            actions.place(button("查看原片") { project(album.id) }, 0, WRAP, 1f, start = 10)
        }
        actions.place(button("跳过检查，回到项目") { project(album.id) })
        task = preview.submit {
            val began = SystemClock.elapsedRealtime()
            try {
                check(OpenCVLoader.initLocal()) { "手机未能加载 OpenCV" }
                val result = SparseMapper().reconstruct(normal.size, { i ->
                    val entry = normal[i]
                    val shot = entry.value
                    runCatching {
                        val bitmap = decode(album.file(shot), 800)
                        try {
                            val w = bitmap.width
                            val h = bitmap.height
                            val pixels = IntArray(w * h)
                            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                            val c = shot.capture
                            val f = c.optDouble("focal_mm") / c.optDouble("sensor_width_mm")
                            val ratio = if (f in 0.35..3.0) f else 0.85
                            val lens = c.optString("physical_id", c.optString("camera_id"))
                            Observation(entry.index + 1, w, h, pixels, max(w, h) * ratio, lens)
                        } finally { bitmap.recycle() }
                    }.getOrNull()
                }, { n -> ui(page) { status.text = "已检查 $n / ${normal.size} 张" } })
                val duration = (SystemClock.elapsedRealtime() - began) / 1000.0
                ui(page) {
                    actionsDone()
                    caption.text = "本段 ${result.path.size} / ${normal.size} 个机位  ·  ${result.cloud.size} 点  ·  %.1f 秒".format(duration)
                    message.text = reviewMessage(result, album.mode)
                    if (result.cloud.isEmpty()) {
                        status.text = "暂时没有可信点云\n所有原片均已保留"
                        return@ui
                    }
                    stage.removeAllViews()
                    val cloud = CloudView(this, result)
                    stage.addView(cloud, FrameLayout.LayoutParams(FILL, FILL))
                    val strip = stack(true).apply {
                        place(button("复位", PANEL, MUTED) { cloud.reset() }, WRAP)
                        place(button("机位", PANEL, AMBER) { cloud.cameraPath = !cloud.cameraPath }, WRAP, start = 8)
                    }
                    stage.addView(strip, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END).apply {
                        setMargins(0, dp(10), dp(10), 0)
                    })
                    stage.addView(label("拖动旋转  ·  双指缩放  ·  局部估计", 12, MUTED).apply { gravity = Gravity.CENTER },
                        FrameLayout.LayoutParams(FILL, dp(36), Gravity.BOTTOM))
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Throwable) {
                if (e !is Exception && e !is LinkageError) throw e
                ui(page) {
                    status.text = "现场检查未完成"
                    message.text = "原片已保存。${e.localizedMessage.orEmpty().take(96)}"
                    actionsDone()
                }
            }
        }
    }
}
