# Galaxy Watch Contact

三星 **Galaxy Watch7（One UI 8 Watch / Wear OS）** × 小米 **HyperOS 4** 深度生态互联双端 LSPosed 模块（手机端 `v0.2.34` + 手表端 `v0.2.40`）。

<table>
  <tr>
    <td align="center" width="50%">
      <img src="docs/posters/poster_phone.png" alt="Galaxy Watch Contact 手机端海报" width="100%" />
      <br /><sub><b>手机端 v0.2.34</b>（HyperOS 4 伴侣）</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/posters/poster_watch.png" alt="Galaxy Watch Contact 手表端海报" width="100%" />
      <br /><sub><b>手表端 v0.2.40</b>（One UI 8 Watch）</sub>
    </td>
  </tr>
</table>

---

## 实机截图一览

| 融合控制中心在线手表卡 | 手机端 One UI 概览 | 手机端全类型联调 |
| :---: | :---: | :---: |
| <img src="docs/screenshots/phone_fusion_watch_card.jpg" width="220" /> | <img src="docs/screenshots/phone_overview.png" width="220" /> | <img src="docs/screenshots/phone_debug_lab.png" width="220" /> |

| 手表表盘原厂 Now Bar 胶囊 | One UI 8 原厂渐变实况大卡 | Wear OS 融合互联主页 |
| :---: | :---: | :---: |
| <img src="docs/screenshots/watch_face_nowbar.png" width="200" /> | <img src="docs/screenshots/watch_nowbar_ride.png" width="200" /> | <img src="docs/screenshots/watch_home.png" width="200" /> |

---

## 完整功能清单

### 手机端（`dev.watchcontact.phone` v0.2.34）
1. **HyperOS 4 融合控制中心第一屏注入**：控制中心第一屏个人设备小横条原生显示圆形手表图标，首次点击秒开在线手表控制卡片（实时电量、`查找手表`、`更多操作`），第二屏融合设备中心防驱逐常驻。
2. **小米生态桌面电量小组件桥接**：负一屏与桌面电量小组件真实展示 Galaxy Watch7 电量与手表图标，自动屏蔽蓝牙重复生成的假耳机电量项。
3. **HyperOS 4 原生超级岛 + 连接弹窗**：复用系统白名单，手表连接与靠近解锁弹出原生超级岛胶囊与连接动画卡片。
4. **手表靠近自动解锁小米手机**：直通 HyperOS 原厂蓝牙解锁通道（`BluetoothUnlockService` + `SystemUI`），免密靠近秒解锁。
5. **小米超级岛 → 手表实况窗全管线同步**：覆盖外卖（美团/饿了么/京东/淘宝）、打车（滴滴/高德车牌与 ETA）、高德/百度/腾讯地图驾车/骑行/步行与地铁公交下一站及换乘、快递取件码（菜鸟/丰巢/顺丰/短信）、短信验证码（含 `SMS_RECEIVED` 广播直推与敏感通知解禁），自动屏蔽下载/更新/营销广告。
6. **微信语音 & 腾讯会议联系人实时推送**：实时捕获 VoIP 通话联系人与会议名称同步手表，替换蓝牙 HFP 虚拟号 `10000`。
7. **双向勿扰与闹钟响铃联动**：手机与手表任一端开关勿扰秒同步；手机闹钟响起联动手表震动并支持远程关闭；查找手表直连拉起三星原厂全屏响铃页。
8. **One UI 7/8 风格伴侣界面与全类型联调**：沉浸全面屏、轻盈顶栏连接胶囊、磨砂白悬浮导航栏与全类型实况窗/弹窗手动联调。
9. **与官方 WatchSync 零冲突互补共存**：主动避让 `watch7plugin`、天气、闹钟、日历、相机与录音，彻底杜绝双钩冲突。

### 手表端（`dev.watchcontact.watch` v0.2.40）
1. **三星生活助手原厂 Now Bar 实况窗桥接**：强制解锁 `OngoingHelper.isSupportNowBar()`，休眠自动静默唤醒 `com.samsung.android.app.sreminder`，以 One UI 8 Watch 原厂低饱和度渐变胶囊 + 展开大卡呈现实况，支持原位无缝刷新与丝滑右滑返回。
2. **三层原生通话页 & 原生通话实况窗 `10000` 联系人修复**：从 Telecom `Call.Details` 数据层、原生 Ongoing Call 通知/实况窗源头层、`incallui` / `dialer` / `wearable.sysui` 渲染层三层接管，实时替换 `10000` / `10000000` / `中国电信` 为真实微信联系人/腾讯会议名。
3. **小米蓝牙耳机原生进三星 BudsController 与电量瓷砖**：小米/红米耳机电量、降噪模式、空间音频原生接入三星手表耳机控制器与电池小组件。
4. **三星原生相机控制器 & 短信防隐藏守卫**：在 `system_server` 拦截 PMS 禁用调用，防止连接小米手机时图标消失。
5. **One UI 8 Watch 日常程序（Routines）解禁**：解除三星日常程序对非三星手机的机型与版本限制。
6. **手势接听自动路由耳机 + 手机生态控制**：接听蓝牙电话自动路由已连耳机；Wear OS Material 3 客户端支持手机媒体/音量控制、查找手机、屏幕共享、截图同步与新/旧实况详情切换。

---

## 测试环境

- **手机**：Xiaomi 15（`24129PN74C`），HyperOS 4.0（`OS4.0.0.16.XOCCNXM`，Android 17 / API 37），KernelSU + Zygisk LSPosed v2.2.0
- **手表**：Samsung Galaxy Watch 7（`SM-L300`），One UI 8 Watch（Android 16 / API 36），KernelSU + Zygisk LSPosed

---

## 下载与反馈

- **雪糕云盘合集（含手机版 + 手表版 APK 与双海报）**：https://pan.xuegaogame.cn/雪糕/GalaxyWatchContact
- **GitHub Releases**：https://github.com/jinyuzerothree-collab/GalaxyWatchContact/releases
- **反馈须知**：**没有日志不要来反馈！** 提交 Issue 请务必附上：机型、系统版本、LSPosed/Root 版本与完整 `logcat` / LSPosed 日志。

---

> 作者：**酷安 @雪糕 OVo** · 如果觉得好用请点个 **Star ★**  
> 声明：仅学习交流，请在下载后 24 小时删除。
