package com.afeicn.aiplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 内存版最小偏好存储：与 SharedPreferences 的整数读写语义一致，供纯 JVM 单测注入。 */
private class FakeIntPreferences : IntPreferences {
    val values = mutableMapOf<String, Int>()
    override fun getInt(key: String, defaultValue: Int): Int = values[key] ?: defaultValue
    override fun putInt(key: String, value: Int) {
        values[key] = value
    }
    override fun keys(): Set<String> = values.keys.toSet()
    override fun remove(key: String) {
        values.remove(key)
    }
}

class EpisodeIndexStoreTest {

    @Test
    fun 保存后能读回() {
        val store = EpisodeIndexStore(FakeIntPreferences())
        store.save("庆余年 第二季", 15)
        assertEquals(15, store.lastOf("庆余年 第二季"))
    }

    @Test
    fun 同剧不同集会覆盖() {
        val store = EpisodeIndexStore(FakeIntPreferences())
        store.save("庆余年 第二季", 12)
        store.save("庆余年 第二季", 15)
        assertEquals(15, store.lastOf("庆余年 第二季"))
    }

    @Test
    fun clean前后名称读写一致() {
        val prefs = FakeIntPreferences()
        val store = EpisodeIndexStore(prefs)
        store.save("  <font>庆余年</font>  第二季  ", 15)
        // 读取侧带 HTML 残渣或多余空白，清洗后仍命中同一个 key。
        assertEquals(15, store.lastOf("庆余年 第二季"))
        assertEquals(15, store.lastOf("<b>庆余年</b> 第二季"))
        assertTrue(prefs.values.containsKey("ep:庆余年 第二季"))
    }

    @Test
    fun 空剧名不写入() {
        val prefs = FakeIntPreferences()
        val store = EpisodeIndexStore(prefs)
        store.save("   ", 15)
        assertTrue(prefs.values.isEmpty())
        assertEquals(0, store.lastOf(""))
    }

    @Test
    fun 超过总集数的脏值按零处理但不回写() {
        // 源上集数会波动（在线抓到 15、离线库知道 100）：读取按 0 掩蔽，盘上原值不能抹，
        // 更大的总集数到手后要能恢复有效——真机事故就是回写 0 把「看到第 12 集」抹没了。
        val prefs = FakeIntPreferences()
        val store = EpisodeIndexStore(prefs)
        prefs.putInt("ep:庆余年", 99)
        assertEquals(0, store.sanitized("庆余年", 15))
        assertEquals(0, store.lastOf("庆余年"))
        assertEquals(99, prefs.getInt("ep:庆余年", -1))
        assertEquals(15, prefs.getInt("eptotal:庆余年", 0))
        assertEquals(99, store.sanitized("庆余年", 100))
        assertEquals(99, store.lastOf("庆余年"))
    }

    @Test
    fun 源波动的小总集数不覆盖已记录的大总集数() {
        val prefs = FakeIntPreferences()
        val store = EpisodeIndexStore(prefs)
        store.save("余红旧事", 12, 36)
        store.save("余红旧事", 12, 20)
        store.sanitized("余红旧事", 20)
        assertEquals(36, prefs.getInt("eptotal:余红旧事", 0))
        assertEquals(12, store.lastOf("余红旧事"))
    }

    @Test
    fun 在线源集数比记录短时续播仍按记录取集() {
        // 真机场景：离线看到第 5 集，在线源这次只抓到 4 集线路。
        // 用源集数校验会把记录判成 0 → 从第 1 集起播 → 回写 1，真进度就没了。
        val store = EpisodeIndexStore(FakeIntPreferences())
        store.save("把黑夜点燃 悬疑剧", 5, 12)
        assertEquals(5, store.lastOf("把黑夜点燃 悬疑剧"))
        assertEquals(5, store.sanitized("把黑夜点燃 悬疑剧", 4))
        // 老数据没记过总集数时，lastOf 也不能因为源集数小就判越界。
        val legacy = FakeIntPreferences().apply { putInt("ep:没记过总量的剧", 5) }
        assertEquals(5, EpisodeIndexStore(legacy).lastOf("没记过总量的剧"))
    }

    @Test
    fun 总集数未知时不误判上界() {
        val store = EpisodeIndexStore(FakeIntPreferences())
        store.save("庆余年", 15)
        assertEquals(15, store.lastOf("庆余年"))
        assertEquals(15, store.sanitized("庆余年", 0))
    }

    @Test
    fun 非法下界和非正集号视为无记录() {
        val prefs = FakeIntPreferences()
        val store = EpisodeIndexStore(prefs)
        store.save("庆余年", -3)
        assertEquals(0, store.lastOf("庆余年"))
        assertEquals(0, store.sanitized("庆余年", 15))
        assertEquals(0, prefs.getInt("ep:庆余年", -1))
    }

    @Test
    fun 同剧带标记标题写进同一把键() {
        val prefs = FakeIntPreferences()
        val store = EpisodeIndexStore(prefs)
        store.save("我不是大师", 7)
        store.save("我不是大师[全集]", 11)
        assertEquals(11, store.lastOf("我不是大师"))
        assertEquals(11, store.lastOf("我不是大师[全集]"))
        assertEquals(listOf("ep:我不是大师"), prefs.values.keys.filter { it.startsWith("ep:") })
    }

    @Test
    fun 尾部全字标记与裸标题同键() {
        // 真机场景：键 `ep:庆余年 第二季全` 来自标题尾巴粘上的「全」字标记。
        val prefs = FakeIntPreferences()
        val store = EpisodeIndexStore(prefs)
        store.save("庆余年 第二季全", 2)
        store.save("庆余年 第二季", 8)
        assertEquals(8, store.lastOf("庆余年 第二季全"))
        assertEquals(8, store.lastOf("庆余年 第二季"))
        assertEquals(1, prefs.values.keys.count { it.startsWith("ep:") })
    }

    @Test
    fun 季名不同的剧不合并() {
        val prefs = FakeIntPreferences()
        val store = EpisodeIndexStore(prefs)
        store.save("庆余年[第一季]", 5)
        store.save("庆余年[第二季]", 9)
        assertEquals(5, store.lastOf("庆余年[第一季]"))
        assertEquals(9, store.lastOf("庆余年[第二季]"))
        assertEquals(2, prefs.values.keys.count { it.startsWith("ep:") })
    }

    @Test
    fun 读取能看见老版本留下的同剧分裂键() {
        val prefs = FakeIntPreferences()
        prefs.putInt("ep:我不是大师", 11)
        prefs.putInt("ep:我不是大师[全集]", 7)
        val store = EpisodeIndexStore(prefs)
        assertEquals(11, store.lastOf("我不是大师"))
        assertEquals(11, store.lastOf("我不是大师[全集]"))
    }

    @Test
    fun 启动合并分裂键取大并删旧键() {
        val prefs = FakeIntPreferences()
        prefs.putInt("ep:我不是大师", 11)
        prefs.putInt("ep:我不是大师[全集]", 7)
        prefs.putInt("eptotal:我不是大师[全集]", 20)
        val store = EpisodeIndexStore(prefs)
        store.mergeVariantKeys()
        assertEquals(11, prefs.getInt("ep:我不是大师", -1))
        assertEquals(20, prefs.getInt("eptotal:我不是大师", -1))
        assertFalse(prefs.values.containsKey("ep:我不是大师[全集]"))
        assertFalse(prefs.values.containsKey("eptotal:我不是大师[全集]"))
    }

    @Test
    fun 改名后进度键搬成新标题旧键查不到() {
        val prefs = FakeIntPreferences()
        val store = EpisodeIndexStore(prefs)
        // 真机上的下载标题：前面一串评分与集数标记，续播键当初就是照它落的。
        val junk = "1.0 全81集 庆余年全世界都以为我是废物太子"
        store.save(junk, 12, 81)
        store.moveTitle(junk, "庆余年")
        assertEquals(12, store.lastOf("庆余年"))
        assertEquals(81, prefs.getInt("eptotal:庆余年", 0))
        assertEquals(0, store.lastOf(junk))
        assertTrue(prefs.values.keys.none { it.contains("废物太子") })
    }

    @Test
    fun 改名连带清掉老标题的分裂键() {
        val prefs = FakeIntPreferences()
        prefs.putInt("ep:老名字", 4)
        prefs.putInt("ep:老名字[全集]", 9)
        val store = EpisodeIndexStore(prefs)
        store.moveTitle("老名字", "新名字")
        assertEquals(9, store.lastOf("新名字"))
        assertTrue(prefs.values.keys.none { it.contains("老名字") })
    }

    @Test
    fun 改名时新标题进度更大就不回退() {
        val prefs = FakeIntPreferences()
        prefs.putInt("ep:老名字", 5)
        prefs.putInt("eptotal:老名字", 30)
        prefs.putInt("ep:新名字", 9)
        EpisodeIndexStore(prefs).moveTitle("老名字", "新名字")
        assertEquals(9, prefs.getInt("ep:新名字", -1))
        // 总集数只增不减：老键上的 30 补进没有总集数的新键
        assertEquals(30, prefs.getInt("eptotal:新名字", 0))
        assertFalse(prefs.values.containsKey("ep:老名字"))
    }

    @Test
    fun 改名搬的是盘上原值不掩成零() {
        val prefs = FakeIntPreferences()
        prefs.putInt("ep:老名字", 99)
        prefs.putInt("eptotal:老名字", 15)
        val store = EpisodeIndexStore(prefs)
        store.moveTitle("老名字", "新名字")
        // 越界值照旧只在读取时掩蔽：按 15 集读不到，99 本身还在，更大的总集数能把它判回有效
        assertEquals(0, store.sanitized("新名字", 15))
        assertEquals(99, prefs.getInt("ep:新名字", -1))
        assertEquals(0, store.lastOf("新名字"))
        assertEquals(99, store.sanitized("新名字", 100))
    }

    @Test
    fun 只差标记的两种写法不搬也不删() {
        val prefs = FakeIntPreferences()
        val store = EpisodeIndexStore(prefs)
        store.save("我不是大师", 11)
        store.moveTitle("我不是大师[全集]", "我不是大师")
        store.moveTitle("庆余年 第二季", "  <font>庆余年</font>  第二季  ")
        assertEquals(11, store.lastOf("我不是大师"))
        assertEquals(listOf("ep:我不是大师"), prefs.values.keys.filter { it.startsWith("ep:") })
    }

    @Test
    fun 没有老键时改名不造键() {
        val prefs = FakeIntPreferences()
        EpisodeIndexStore(prefs).moveTitle("没存过的剧", "新名字")
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun 站点脏标题与干净剧名读同一把进度() {
        // 真机场景：首页大卡带着搜索页脏标题续播，离线详情页用下载记录的干净剧名读进度。
        // 两边认成两部剧 → 详情页读到 0、退回第 1 集，再回写成 1 把真进度永久压住。
        val prefs = FakeIntPreferences()
        val store = EpisodeIndexStore(prefs)
        store.save("9.0 第12集已完结 把黑夜点燃 悬疑剧", 8, 12)
        assertEquals(8, store.lastOf("把黑夜点燃 悬疑剧"))
        assertEquals(8, store.lastOf("把黑夜点燃"))
        assertEquals(8, store.sanitized("把黑夜点燃", 12))
        assertEquals(1, prefs.values.keys.count { it.startsWith("ep:") })
        // 反向也要通：先按干净剧名落键，脏标题读得到。
        store.save("把黑夜点燃", 11, 12)
        assertEquals(11, store.lastOf("9.0 第12集已完结 把黑夜点燃 悬疑剧"))
        assertEquals(1, prefs.values.keys.count { it.startsWith("ep:") })
    }

    @Test
    fun 启动合并把脏标题与干净剧名的进度并到一把键() {
        val prefs = FakeIntPreferences()
        prefs.putInt("ep:9.0 第12集已完结 把黑夜点燃 悬疑剧", 8)
        prefs.putInt("eptotal:9.0 第12集已完结 把黑夜点燃 悬疑剧", 12)
        prefs.putInt("ep:把黑夜点燃 悬疑剧", 1)
        val store = EpisodeIndexStore(prefs)
        store.mergeVariantKeys()
        assertEquals(8, store.lastOf("把黑夜点燃"))
        assertEquals(1, prefs.values.keys.count { it.startsWith("ep:") })
        assertEquals(12, prefs.values["eptotal:9.0 第12集已完结 把黑夜点燃 悬疑剧"])
    }
}
