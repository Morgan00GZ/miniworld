package com.miniworld.data

import android.content.Context
import com.miniworld.model.LayoutPreset
import com.miniworld.model.Scene
import com.miniworld.model.Slot
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 场景持久化。
 *
 * 用 SharedPreferences + org.json 而不是 Room/DataStore：数据结构很小（一个场景 × 一个槽位），
 * 引入数据库只增加构建体积和依赖风险，换不来任何东西。
 */
class SceneStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun loadScenes(): List<Scene> {
        val raw = prefs.getString(KEY_SCENES, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                array.optJSONObject(i)?.let { parseScene(it) }
            }
        }.getOrElse { emptyList() }
    }

    fun saveScenes(scenes: List<Scene>) {
        val array = JSONArray()
        scenes.forEach { array.put(sceneToJson(it)) }
        prefs.edit().putString(KEY_SCENES, array.toString()).apply()
    }

    fun upsert(scene: Scene) {
        val scenes = loadScenes().toMutableList()
        val index = scenes.indexOfFirst { it.id == scene.id }
        if (index >= 0) scenes[index] = scene else scenes += scene
        saveScenes(scenes)
    }

    fun delete(id: String) {
        saveScenes(loadScenes().filterNot { it.id == id })
        if (activeSceneId() == id) setActiveScene(null)
    }

    fun newScene(name: String = "新场景"): Scene = Scene(
        id = UUID.randomUUID().toString(),
        name = name,
        // 默认「一个全屏 + 其余隐形保活」：用户明确要求"小窗别出现、保活在后台、
        // 用按钮切回前台"。其余窗口缩到 2×2 像素，进程照样活着，但看不见。
        preset = LayoutPreset.SOLO_KEEPALIVE,
        slots = emptyList()
    )

    fun activeSceneId(): String? = prefs.getString(KEY_ACTIVE, null)

    fun setActiveScene(id: String?) {
        prefs.edit().apply {
            if (id == null) remove(KEY_ACTIVE) else putString(KEY_ACTIVE, id)
        }.apply()
    }

    fun activeScene(): Scene? {
        val id = activeSceneId() ?: return null
        return loadScenes().firstOrNull { it.id == id }
    }

    /**
     * 记住"上次哪条启动策略成功了"。
     * 下次直接用它，省掉盲试带来的黑屏闪烁。
     */
    /**
     * 「倒置熄屏」上次是不是开着的。
     *
     * 只记「用户想要」，不记「锁现在在不在」：锁活在 Shizuku 的 UserService 进程里，
     * 进程一没锁就没了，把它当成持久状态显示就是骗人。开工时按这个值自动再拿一次。
     */
    fun invertScreenOff(): Boolean = prefs.getBoolean(KEY_INVERT, false)

    fun setInvertScreenOff(on: Boolean) {
        prefs.edit().putBoolean(KEY_INVERT, on).apply()
    }

    /**
     * 掉线后是否自动把应用重新拉起来。默认 **开**。
     *
     * 默认开：挂机的典型用法是"放着不管"，死了不吭声等于白挂。
     * 但不是每个游戏都能直接续跑——需要重新登录的那类，自动重开只是反复弹出登录界面，
     * 人不在时更没意义。所以给一个开关：关掉后**仍然**记「已掉线」并在界面与常驻通知里提示，
     * 只是不再执行 `force-stop + am start`。
     *
     * 注意它只控制"重开"这一个动作，与保活（白名单 / 待机桶 / appops，见 KeepAlive）
     * 没有任何关系：关掉它，进程照样不被冻结。
     */
    fun autoRelaunch(): Boolean = prefs.getBoolean(KEY_AUTO_RELAUNCH, true)

    fun setAutoRelaunch(on: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_RELAUNCH, on).apply()
    }

    fun workingStrategy(): String? = prefs.getString(KEY_STRATEGY, null)

    fun setWorkingStrategy(strategy: String?) {
        prefs.edit().apply {
            if (strategy == null) remove(KEY_STRATEGY) else putString(KEY_STRATEGY, strategy)
        }.apply()
    }

    // ------------------------------------------------------------------ JSON

    private fun sceneToJson(scene: Scene): JSONObject = JSONObject().apply {
        put("id", scene.id)
        put("name", scene.name)
        put("preset", scene.preset.name)
        put("slots", JSONArray().apply {
            scene.slots.forEach { slot ->
                put(JSONObject().apply {
                    put("index", slot.index)
                    put("packageName", slot.packageName)
                    put("component", slot.component ?: JSONObject.NULL)
                    put("label", slot.label)
                    // 不写进去的话，重启 App 后分身那份（user 999）会退化成主系统那份
                    put("userId", slot.userId)
                })
            }
        })
    }

    private fun parseScene(json: JSONObject): Scene {
        val slotsArray = json.optJSONArray("slots") ?: JSONArray()
        val slots = (0 until slotsArray.length()).mapNotNull { i ->
            slotsArray.optJSONObject(i)?.let { s ->
                Slot(
                    index = s.optInt("index", i),
                    packageName = s.optString("packageName"),
                    component = s.optString("component").takeIf { it.isNotBlank() && it != "null" },
                    label = s.optString("label", s.optString("packageName")),
                    userId = s.optInt("userId", 0)
                )
            }
        }

        return Scene(
            id = json.optString("id", UUID.randomUUID().toString()),
            name = json.optString("name", "未命名场景"),
            preset = LayoutPreset.fromName(json.optString("preset")),
            slots = slots
        )
    }

    private companion object {
        /**
         * SharedPreferences **文件名**（不是键名）：`/data/data/com.miniworld/shared_prefs/<这里>.xml`。
         *
         * 2026-11-30 由 `onestep_scenes`（改名前的「一步工作台」）改为 `miniworld_scenes`。
         * **故意不写迁移**：改名之后旧文件读不到，升级等于清空，需要重新「更换」选应用、
         * 重开一次倒置熄屏。这份数据只有"上次选了谁 / 开关开没开"这点内容，重设一次
         * 比写迁移安全得多（迁移写错会静默把存档覆盖成空，见《项目文档》§6）。
         *
         * 哪天真要做迁移：先把旧文件备份出来（`adb shell run-as com.miniworld cat
         * shared_prefs/onestep_scenes.xml`），再按「读旧 → 校验 → 写新 → 读回比对 → 保留旧键」
         * 的顺序来，且**绝不在"读到空"时写回**。
         */
        const val PREFS = "miniworld_scenes"
        const val KEY_SCENES = "scenes"
        const val KEY_ACTIVE = "active_scene"
        const val KEY_STRATEGY = "working_strategy"
        const val KEY_INVERT = "invert_screen_off"
        const val KEY_AUTO_RELAUNCH = "auto_relaunch"
    }
}
