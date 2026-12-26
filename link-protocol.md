# Galaxy Watch Contact 帧协议规范

通道：蓝牙 SPP RFCOMM，UUID = `98b97136-36a2-11ea-8467-484d7e99a198`（与既有 CompanionLink / LinkHub 向后兼容）。  
手机端（`:phone-app`）为 RFCOMM 服务端；手表端（`:watch-app`）为 RFCOMM 客户端并带自动重连。

## 二进制帧格式

```
[u8 type][u16 length (Little-Endian)][u8[length] payload (UTF-8 JSON / bytes)]
```

最大单帧负载：`65535` 字节。旧端收到未知帧类型时应静默忽略。

## 帧类型定义表

| Type | 常量名 | 方向 | 负载格式说明 |
| :--- | :--- | :--- | :--- |
| `0x01` | `CARD` | Phone → Watch | 灵动岛进度卡片 / 短信验证码结构化 JSON (`type, title, text, steps, stepIndex, stepTotal, code?, etaMinutes?, time`) |
| `0x02` | `KEYMAP` | Phone → Watch | 保留向后兼容 |
| `0x03` | `AI_REPORT` | Phone → Watch | 保留向后兼容 |
| `0x04` | `AI_REPORT_REQUEST` | Watch → Phone | 保留向后兼容 |
| `0x05` | `SCREEN_FRAME` | Watch → Phone | 屏幕共享帧 JSON (`{img: base64_jpeg, name, w, active}`) |
| `0x06` | `CAMERA_CMD` | Watch → Phone | 相机控制指令 JSON (`{cmd, msgId, value}`，同时兼容三星 `SyncConstants.MessageTo` 与通用动作) |
| `0x10` | `PING` | 双向 | 心跳探测，对端原样回 `PONG` |
| `0x11` | `PONG` | 双向 | 心跳响应 |
| `0x12` | `FIND_DEVICE` | 双向 | 响铃查找 (`{target: "phone"|"watch", action: "start"|"stop"}`) |
| `0x13` | `WATCH_STATUS` | Watch → Phone | 手表身份与状态 (`{did, name, model, mac, battery, charging, budsName, budsBatteryL, budsBatteryR, budsBatteryC}`)；供手机端 `MiConnectFusionHook` 注入真·小米融合设备中心 |
| `0x14` | `FUSION_DEVICES` | Phone → Watch | 小米融合设备中心实时设备列表 (`{phoneName, phoneBattery, hookActive, devices: [{id, name, type, online, battery, active, capabilities: [...]}]}`) |
| `0x15` | `FUSION_CONTROL` | Watch → Phone | 手表操控小米生态设备指令 (`{deviceId, action, value}`) |
| `0x16` | `CAMERA_STATE` | Phone → Watch | 手机相机状态回灌三星原生 `CameraController` (`{msgId, value}`) |
| `0x17` | `CAMERA_PREVIEW` | Phone → Watch | 手机相机取景/成片缩略图 (`{img: base64_jpeg, type, time}`) |
| `0x18` | `FUSION_EVENT` | Phone → Watch | 手机端 `MiwearCore.call` 拦截到的原生融合中心下发事件 (`{did, callType, payloadB64}`) |
| `0x19` | `SMS_SEND` | Watch → Phone | 手表原版 Google 短信拦截到的发信请求 (`{reqId, address, body, time}`)，手机用本机 SIM / 小米短信发出 |
| `0x1A` | `SMS_SEND_RESULT` | Phone → Watch | 手机发信回执 (`{reqId, ok, error}`) |
| `0x1B` | `SMS_SYNC` | Phone → Watch | 手机小米短信库批量历史会话同步 (`{items: [{id, address, contactName, body, date, box}]}`) |
| `0x1C` | `SMS_INCOMING` | Phone → Watch | 手机实时新收/新发短信单条推表 (`{id, address, contactName, body, date, box}`)，写入手表 `content://sms` 供 Google 短信展示 |
