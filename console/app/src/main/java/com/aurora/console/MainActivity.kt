package com.aurora.console

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.aurora.console.control.ControlClient
import com.aurora.console.data.ProfileStore
import com.aurora.console.ui.AuroraApp

/**
 * 只做宿主:建依赖、开 edge-to-edge、把整棵树交给 AuroraApp。
 * 页面与导航在 ui/(见 docs/05 §6)。
 *
 * P2-2 安全约定:本 Activity 是 Console 唯一 `exported=true` 的组件(桌面 LAUNCHER
 * 必须),因此任意本机 App 都能带任意 action/extras/data 拉起它。Console 的全部页面
 * 状态都来自本机存储,启动器传的入口 Intent 没有任何需要读取的字段 —— 所以这里在
 * onCreate 一进来就把入口 Intent 换成一张白纸(ACTION_MAIN、无 extras/data/component),
 * 不读、不转发、不据此切环境或直发 Intent,从源头堵住"外部 App 注入 extras"的面。
 * 静态断言见 ConsoleSurfaceTest(禁止 MainActivity 出现 getIntent/getStringExtra 等)。
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 丢弃外部入口 Intent(可能带 commandLineArgs 之类的任意 extras / 显式 action / data)。
        // setIntent 换掉原对象:后续读取入口 Intent 拿到的只剩 ACTION_MAIN。
        setIntent(Intent(Intent.ACTION_MAIN))
        enableEdgeToEdge()
        val store = ProfileStore(this)
        val control = ControlClient(this)
        setContent { AuroraApp(store, control) }
    }
}
