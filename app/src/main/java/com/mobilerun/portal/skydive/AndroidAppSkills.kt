package com.mobilerun.portal.skydive

/**
 * Compact built-in Chinese Android & Samsung One UI operation skills (v1.0.17).
 * - Zero Android framework dependencies so it can be unit-tested on JVM.
 * - Core skills (~430 chars) give Gemini immediate knowledge of Chinese Super-App flows
 *   without requiring high thinking latency or user hand-holding.
 * - Per-package skills inject focused hints only for the active foreground app.
 */
internal object AndroidAppSkills {
    val CORE_SKILLS: String = buildString {
        append("【安卓中文常用软件技能（熟记直接用，勿复述）】\n")
        append("1. 通用手势：往下翻看更多用手指向上滑(y1=780,y2=260)；回到页面最顶部用手指向下滑(y1=280,y2=800)；长按消息或条目呼出删除/撤回/更多菜单；输入框若是“按住说话”先点左下角键盘图标切换文字输入。\n")
        append("2. 微信：发现页「朋友圈」旁红底数字=新点赞/评论通知；看谁点赞或评论必须进朋友圈后手指向下滑回最顶部，点封面下方的黑色「X条新消息」条（或走「我→朋友圈→右上角消息图标」），严禁往下刷别人动态找点赞；搜人/群/文件传输助手点顶部放大镜；长按消息气泡选删除或撤回。\n")
        append("3. 企业微信：底部切换消息/邮件/文档/工作台/通讯录，顶部放大镜搜同事/客户/文件传输助手。\n")
        append("4. 淘宝/拼多多：顶部搜索栏搜商品；底部「我的淘宝/个人中心」查订单与物流；进店铺或客服点左下角。\n")
        append("5. 抖音/小红书：顶部放大镜搜索；底部「消息」看谁点赞/评论/私信；底部「我」看自己主页。\n")
        append("6. 高德/百度地图：点搜索框输入目的地→选结果→点「路线/导航」；三星系统设置直接点顶部放大镜搜设置项最快。")
    }

    private val PKG_HINTS = mapOf(
        "com.tencent.mm" to "微信：看朋友圈谁点赞/评论→必须滑回朋友圈最顶部点封面下方黑色「X条新消息」（或我→朋友圈→右上角消息），勿往下刷别人动态；聊天下方若是「按住说话」先点左下角键盘图标；长按消息气泡可删除/撤回；顶部放大镜搜人或文件传输助手。",
        "com.tencent.wework" to "企业微信：顶部放大镜搜同事/客户/文件传输助手；底部切消息/文档/工作台/通讯录；聊天页长按消息可转发/删除/撤回。",
        "com.taobao.taobao" to "淘宝：顶部搜索框搜商品；底部「购物车」看加购；底部「我的淘宝」看待付款/待发货/待收货/物流；遇付款先确认。",
        "com.xunmeng.pinduoduo" to "拼多多：顶部搜索框搜商品；底部「个人中心」看订单与物流；遇付款先确认。",
        "com.ss.android.ugc.aweme" to "抖音：上滑切下一个视频；顶部放大镜搜内容；底部「消息」看点赞/评论/私信；右侧为点赞/评论/收藏/转发。",
        "com.xingin.xhs" to "小红书：顶部放大镜搜笔记；底部「消息」看赞和收藏/评论；底部「我」看自己发布的笔记。",
        "com.autonavi.minimap" to "高德地图：点搜索框输入目的地→选地址→点路线/开始导航；可点回家/去公司一键导航。",
        "com.baidu.BaiduMap" to "百度地图：点搜索框输入目的地→选地址→点路线/开始导航。",
        "com.eg.android.AlipayGphone" to "支付宝：仅查看账单或入口，任何付款/转账/扫一扫支付必须先向用户口头确认。",
        "com.android.settings" to "三星设置：直接点右上角放大镜搜索关键词（如蓝牙、Wi-Fi、音量、电池、应用）比逐级翻菜单快得多。",
        "com.sec.android.gallery3d" to "三星相册：底部切换图片/相册/动态；点开图片后底部可分享/编辑/删除。",
        "com.samsung.android.messaging" to "三星短信：顶部放大镜搜联系人或内容；严禁自动读取或复述验证码。",
        "com.samsung.android.dialer" to "三星电话：底部切换拨号键盘/最近通话/联系人。",
        "com.samsung.android.app.notes" to "三星笔记：右下角加号新建笔记；顶部放大镜搜索历史笔记。",
    )

    private val APP_ALIASES = mapOf(
        "朋友圈" to listOf("微信"),
        "企微" to listOf("企业微信"),
        "微信企业版" to listOf("企业微信"),
        "地图" to listOf("高德地图", "百度地图", "腾讯地图"),
        "导航" to listOf("高德地图", "百度地图"),
        "打车" to listOf("滴滴出行", "高德地图"),
        "外卖" to listOf("美团", "饿了么"),
        "备忘录" to listOf("三星笔记", "笔记", "备忘录"),
        "记事本" to listOf("三星笔记", "笔记", "备忘录"),
        "图库" to listOf("相册", "图库"),
        "照片" to listOf("相册", "图库"),
        "短信" to listOf("信息", "短信"),
        "电话" to listOf("电话", "拨号"),
        "浏览器" to listOf("Chrome", "三星浏览器", "浏览器"),
        "音乐" to listOf("酷狗概念版", "汽水音乐", "QQ音乐", "网易云音乐"),
        "梯子" to listOf("FlClash", "Clash"),
        "代理" to listOf("FlClash", "Clash"),
        "节点" to listOf("FlClash", "Clash"),
        "相机" to listOf("相机"),
        "拍照" to listOf("相机"),
        "闹钟" to listOf("时钟"),
        "计算器" to listOf("计算器"),
    )

    /** Returns focused operation tips for the given foreground package, or empty string if unknown. */
    fun hintForPackage(pkg: String?): String {
        if (pkg.isNullOrBlank()) return ""
        return PKG_HINTS[pkg] ?: ""
    }

    /** Returns ordered candidate app names (exact input first, then known Chinese colloquial aliases). */
    fun resolveAliases(raw: String): List<String> {
        val clean = raw.trim().trim('"', '\'', '“', '”', '「', '」')
        if (clean.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        out += clean
        APP_ALIASES[clean]?.let { out.addAll(it) }
        for ((k, vals) in APP_ALIASES) {
            if (clean.contains(k)) out.addAll(vals)
        }
        return out.toList()
    }
}
