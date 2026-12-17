# Dimina 能力与兼容性参考

[文档中心](./README.md) · [架构图](./Architecture-Diagram.md) · [生命周期](./Architecture-Lifecycle.md)

本文记录当前经过确认的模板标签、内置组件、`wx` API 和宿主扩展能力。它是兼容性基线，不等同于微信小程序完整能力集合，也不保证同名能力在四个平台上的细节完全一致。

使用本页时建议按以下顺序判断：

1. 确认语法、组件或 API 已列入支持范围。
2. 查看目标平台列；未支持的平台必须提供降级路径。
3. 在运行时使用 `wx.canIUse()`（目标平台支持时）保护可选能力。
4. 对相机、定位、文件、同层渲染等平台相关能力，在真机验证权限、失败回调和最终画面。

> 本文档是编译器兼容性提示清单的唯一数据源。修改组件表或 API 表后，需要在 `fe/` 下运行 `pnpm --filter @dimina/compiler sync:compat` 生成对应 JS 文件；可运行 `pnpm --filter @dimina/compiler check:compat` 只读检查两者是否一致。

宿主字库注册与字体加载的接入方法见[复用宿主 App 的字体](./Host-Fonts.md)。

## 语法兼容处理

Dimina 的 render runtime 使用 Vue，但模板编译器和组件 runtime 会把以下行为统一为小程序语义：

- **具名插槽的显示逻辑**

    同一组件下的多个同名具名插槽会按声明顺序合并渲染。例如 `<text slot="info">成功</text><text slot="info">失败</text>` 会同时显示两个节点；动态插槽也使用相同的合并规则。

- **组件属性的默认值**

    属性声明会独立于 Vue props 完成默认值、主类型转换和 `optionalTypes` 匹配。布尔属性使用小程序真值转换，未传入的字符串、数字、布尔、数组属性分别回退为 `''`、`0`、`false`、`[]`，初始化和后续更新采用同一规则。

- **循环内的访问限制**

    同一节点同时声明 `wx:for` 和 `wx:if` 时，编译器会先建立循环作用域，再在作用域内执行条件判断，因此 `wx:if` 可以直接访问当前项和索引。

- **组件样式隔离**

    自定义组件支持 `isolated`、`apply-shared` 和 `shared` 三种样式隔离模式。未声明时默认为 `isolated`；`apply-shared` 允许 `app.wxss`、页面 WXSS 和共享组件样式进入组件内部；`shared` 在此基础上也允许组件 WXSS 作用于页面及其他允许共享的组件，但不会穿透 `isolated` 组件的内部节点。

    `styleIsolation` 可以写在组件 JSON 或 `Component({ options })` 中；旧写法 `addGlobalClass: true` 等同于 `apply-shared`。运行时新增或移除节点时会继续沿用相同隔离边界，无需业务代码补样式类。

- **使用未预先声明的 data 字段**

    Page 和 Component 可以通过 `setData()` 新增未在初始 `data` 中声明的字段。service 会立即把字段写入逻辑数据；render 收到更新后会补充对应的 Vue 响应式根字段并刷新组件代理，因此模板可以直接使用新增字段。

    顶层字段和嵌套路径均受支持。路径中不存在的中间节点会根据下一段路径自动创建为对象或数组；方括号只接受数字下标，字段名中的点号或方括号需要使用反斜杠转义。

    ```js
    Page({
      data: {},
      onLoad() {
        this.setData({
          status: 'ready',
          'user.profile.name': 'Dimina',
          'items[0]': { id: 1 },
          'literal\\.key': 'value',
        })
      },
    })
    ```

    上例中的 `status`、`user`、`items` 和 `literal.key` 都不需要提前声明。直接执行 `this.data.status = 'ready'` 只会修改当前逻辑层对象，不会建立一次可靠的跨线程视图更新；需要让模板更新时仍应使用 `setData()`。

- **组件初始属性与生命周期**

    默认情况下，`created` 中可读取属性默认值；父组件传入的初始值会在 `created` 后写入，然后依次执行 data observer 和 property observer。如果组件开启 `options.propertyEarlyInit: true`，则初始属性和 observer 会在 `created` 前完成。`lifetimes` 中的同名回调优先于顶层生命周期字段，behavior 也遵循相同规则。

## 组件列表

该表是编译器兼容性清单的数据源，因此保持单列格式。

| 组件               |
| ------------------ |
| block              |
| button             |
| canvas             |
| checkbox           |
| checkbox-group     |
| cover-image        |
| cover-view         |
| form               |
| icon               |
| image              |
| input              |
| label              |
| map                |
| movable-area       |
| movable-view       |
| navigation-bar     |
| navigator          |
| picker             |
| picker-view        |
| picker-view-column |
| progress           |
| radio              |
| radio-group        |
| rich-text          |
| scroll-view        |
| slider             |
| slot               |
| swiper             |
| swiper-item        |
| switch             |
| template           |
| text               |
| textarea           |
| video              |
| view               |
| web-view           |
| wxs                |
| include            |
| import             |

说明：

- 该列表包含运行时内置组件，以及编译期支持的 WXML 模板标签（如 `slot`、`template`、`wxs`、`include`、`import`）。
- `map` 提供基于宿主 provider 的基础能力。Android / iOS / Harmony 可选接入高德原生 SDK，Web 使用高德 JS API；需要注册 provider、配置平台 Key 和隐私授权。详见[地图接入](./Map-Integration.md)。
- 同层渲染组件 `video` 已支持 Android / iOS / Harmony；`camera` 已支持 Android（CameraX 手动 TextureView 供给 + `setTransform` 垫层合成，CameraContext 支持 `takePhoto` / `zoom`，并可为 `dsh-objdetect` attach 检测提供帧源，见下文 [dshObjDetect](#宿主扩展模块dshobjdetect原生摄像头--ai-物体识别)）。
- tabBar 已支持 Android / iOS / Harmony。

### Android 同层渲染限制

Android 端当前不修改系统 WebView / Chromium 内核，因此同层渲染不是浏览器内核级的 DOM 合成能力，而是通过「原生组件在 WebView 背后 + WebView 按需透明 + Web 命中测试转发手势」实现。该方案能满足 HTML 元素覆盖在原生 `video` 上方的常见场景，但存在以下限制：

- 仅支持已接入原生背板方案的组件；当前覆盖 `video` 与 `camera`。
- 原生组件不真正参与 DOM 渲染树、CSS `z-index` 层叠和浏览器 compositor 合成。
- HTML 元素可以覆盖在原生组件上方；原生组件只能通过透明占位区域显示出来。
- 暂不支持 CSS `clip-path`、复杂 `transform`、filter、mask、非矩形裁剪等效果与原生组件同步。
- 手势以 Web 侧命中测试为准：触摸命中原生占位节点时转发给原生组件，命中 HTML 覆盖元素时由 WebView 自己处理。
- WebView 透明仅在存在可见原生组件时按需开启，组件全部卸载或隐藏后会恢复默认背景。

### `<camera>` 组件（Android 同层渲染）

Android 用 CameraX 手动 SurfaceTexture 通路（TextureView 载体）按垫层方案合成，
CameraContext 能力入口 `wx.createCameraContext()`。运行时权限走 `scope.camera`：
组件 mount 时页内申请，拒绝回 `binderror`，授权后自动出流。

**垫层透明契约（必读）**：垫层方案下原生相机画面位于 WebView **之下**，页面在组件
rect 的绘制必须**完全透明**（祖先链上任何一层画了不透明背景都会盖住画面），否则
预览黑屏。正反例：

```xml
<!-- ✅ 正例：组件容器背景透明，透出下层原生画面 -->
<view class="cam-stage">            <!-- .cam-stage 不设 background -->
  <camera id="cam" ...></camera>
</view>
```
```css
/* ✅ 正例配套：容器只做圆角/裁切，不画背景 */
.cam-stage { position: relative; width: 100%; border-radius: 16rpx; overflow: hidden; }
```

```xml
<!-- ❌ 反例：容器画不透明背景（哪怕黑色），会整层盖住原生相机画面 → 黑屏 -->
<view class="cam-stage cam-stage-black">
  <camera id="cam" ...></camera>
</view>
```
```css
/* ❌ 反例配套：黑底会挡住下层画面；且祖先链（card/page 等）同样不能画不透明背景 */
.cam-stage-black { background: #000; }
```

- 想要「组件未就绪时显示占位色」：占位应画在 `<camera>` **插槽内容**里（slot 内容
  绘制在组件区域上层的 WebView 内），而不是容器背景。
- 检测框/字幕等需要叠画在画面上的元素：放在组件 rect 内的 `<canvas type="2d">`
  或普通 view（WebView 层，绘制在原生画面之上），配 `background: transparent`。
- `previewRendersWhenAttachedDirectlyToRoot`（androidTest）锁定该契约回归。

组件属性（与微信对齐，支持 `propsUpdate` 动态更新）：

| 属性             | 说明                                                                 |
| ---------------- | -------------------------------------------------------------------- |
| `device-position` | `front` / `back`（切换重建绑定）                                     |
| `resolution`     | `low` / `medium` / `high`（目标 480p / 720p / 1080p，切换重建绑定）   |
| `flash`          | `auto` / `on` / `off` / `torch`                                      |
| `center-crop`    | `true`（默认，FILL_CENTER）/ `false`（FIT_CENTER）                    |
| `mode`           | `normal` / `scanCode`（v1 均为预览，扫码识别未接入）                  |

组件事件：

| 事件          | detail                          | 说明                                             |
| ------------- | ------------------------------- | ------------------------------------------------ |
| `bindinitdone` | `{ maxZoom }`                  | 相机绑定成功；maxZoom 供 zoom 滑条上限           |
| `binderror`   | `{ errMsg }`                    | 权限拒绝 / 相机初始化失败                        |
| `bindstop`    | `{}`                            | 页面隐藏/切后台相机停止；回前台自动恢复          |

CameraContext 方法（Android）：

- `takePhoto({ quality, success, fail })`：quality `high`（默认，原图保留 EXIF）/
  `normal` / `low`（旋正重编码 JPEG 85/60）；success 回
  `{ tempImagePath, width, height }`，路径为 `difile://` 临时文件（落调用方小程序
  沙盒 temp 根），可直接用于 `<image>` / `wx.uploadFile`。
- `zoom({ zoom, success, fail })`：`CameraControl.setZoomRatio`，请求值钳到
  `[1, maxZoom]`；success 回 `{ zoom, maxZoom }`（实际生效值与设备上限）。
- `cameraId`：可选参数；多相机页面可显式指定目标组件，缺省绑定当前页第一个
  `<camera>`（对齐微信 CameraContext 语义）。
- `startRecord` / `stopRecord` 沿用既有 `startRecordCamera` / `stopRecordCamera`
  通道，v1 未接入原生录制。

## 模板语法支持

| 能力       | 支持说明                                                                                                      |
| ---------- | ------------------------------------------------------------------------------------------------------------- |
| `slot`     | 支持默认插槽、具名插槽，以及 `slot="{{name}}"` 形式的动态插槽。具名插槽会转换为 Vue 插槽语法。                |
| `template` | 支持通过 `<template name="...">` 定义模板，并通过 `<template is="..." data="...">` 使用模板。模板内容会在编译期收集并注入。 |
| `wxs`      | 支持内联 WXS 和 `src` 外链 WXS；支持 WXS 内部 `require` 相对路径依赖，npm 组件内的 WXS 路径会做适配。          |
| `include`  | 支持将目标 WXML/DDML 文件中除 `template`、`wxs`、`dds` 外的内容内联到当前位置；`include` 节点上的条件属性会保留并包裹到生成节点上。 |
| `import`   | 支持导入目标 WXML/DDML 文件中的 `template` 与相关 WXS 依赖，导入节点本身会在编译期移除。                      |

## 自定义全局 API 命名空间

Android、iOS 与 Harmony SDK 支持宿主配置自定义的全局 API 命名空间，使小程序可以通过自定义前缀（如 `custom.xxx()`）访问与 `wx.xxx()` 相同的 API 集合。命名空间必须在逻辑引擎创建前配置。

### 使用场景

自定义命名空间主要用于兼容已有别名，例如让同一份业务代码通过 `myapp.xxx()` 调用宿主暴露的 API。它只是 `wx` API 集合的额外入口，不会自动隔离数据、权限或不同租户的运行时。

### 宿主接入方式

#### Web 命名空间

仓库内默认 Web 容器会在创建 Worker 时读取宿主提供的 `getApiNamespaces()`，但当前没有对外暴露与原生 SDK 等价的 `AppManager.setup()` 公共接口。直接使用默认 Web 示例时请继续使用 `wx`；自定义宿主需要在创建逻辑 Worker 前把命名空间注入容器配置。

#### Android 命名空间

```kotlin
val config = Dimina.DiminaConfig.Builder()
    .addApiNamespace("myapp")
    .build()

Dimina.init(context, config)
```

#### iOS 命名空间

```swift
DMPAppManager.sharedInstance().setup(apiNamespaces: ["myapp"])
```

#### HarmonyOS 命名空间

```ts
DMPApp.init(context, { apiNamespaces: ["myapp"] })
```

## 自定义虚拟文件协议前缀

虚拟文件前缀缺省为 `difile://`。自定义值必须是以 `://` 结尾的自定义 URI scheme，不能使用 `http`、`https`、`file`、`dimina` 等系统或 SDK 保留 scheme，并在首个小程序逻辑引擎创建前配置；SDK 会把同一个归一化后的值同时用于原生路径解析和 service 层 `wx.env.USER_DATA_PATH`。

```ts
// Web：按容器实例隔离
createContainer({ mount, virtualFilePrefix: 'host-file://' })
```

```kotlin
// Android
Dimina.DiminaConfig.Builder()
    .setVirtualFilePrefix("host-file://")
    .build()
```

```swift
// iOS
DMPAppManager.sharedInstance().setup(
    apiNamespaces: [],
    virtualFilePrefix: "host-file://"
)
```

```ts
// HarmonyOS
DMPApp.init(context, { virtualFilePrefix: 'host-file://' })
```

## API 列表

状态说明：`✓` 表示该平台已有对应实现；`✗` 表示当前未提供。能力入口存在但目标平台未实现时，仍按不支持处理。本表是已经完成源码链路核对的兼容性基线；API 尚未列入表格只表示“未完成兼容性确认”，不能据此判断它未实现。

地图 `createMapContext` 通过共享 Render 路由到宿主选择的 provider。移动端需接入可选原生 provider 模块，Web 需配置 JS provider；未配置时调用会失败。支持的方法、服务商差异和真机验证边界见[地图接入](./Map-Integration.md)。

蓝牙能力还要求宿主声明系统权限。仓库示例已经补齐 Android 蓝牙/定位权限、iOS 蓝牙用途说明和 HarmonyOS `ohos.permission.ACCESS_BLUETOOTH`；集成 SDK 的宿主应用需要提供等价配置。

局域网能力要求宿主允许网络和局域网访问。Android 宿主需要声明 `INTERNET`，使用多播发现时还需要 `CHANGE_WIFI_MULTICAST_STATE`；调用 `TCPSocket.bindWifi` 还需要申请 `ACCESS_FINE_LOCATION`，Android 13 及以上同时需要 `NEARBY_WIFI_DEVICES`。iOS 宿主需要提供 `NSLocalNetworkUsageDescription`，使用 mDNS 时还必须在 `NSBonjourServices` 中列出业务实际使用的服务类型；HarmonyOS 宿主需要声明 `ohos.permission.INTERNET`。`TCPSocket.bindWifi` 是微信仅在 Android 提供的能力。

跨小程序导航从宿主已打包的目标资源中按 `appId` 解析入口；当前 `envVersion` 仅支持 `release`，不解析 `shortLink`。`navigateToMiniProgram` 可省略 `path` 并使用目标首页；Web 端支持 `noRelaunchIfPathUnchanged`，原生端在该值为 `true` 时会明确返回不支持。`navigateBackMiniProgram` 仅能返回直接打开当前实例的来源小程序，`restartMiniProgram` 必须提供 `path` 且会重建完整运行时。

跨小程序呈现采用“一个前台实例 + 后台实例栈”：A 打开 B 时，A 只触发 App/Page Hide，逻辑引擎、页面栈和宿主订阅继续保留；B 返回或退出后恢复同一个 A 实例并触发 App/Page Show。详细生命周期、销毁边界和系统后台限制见[多小程序运行](./Multi-Mini-Program.md)。

微信小游戏通过 `app.runtimeType = "game"` 进入无 Page/WXML 的 Canvas 运行模式。下表中的小游戏入口、Canvas、触摸和前后台事件由共享 Service/Render 实现，四端容器负责透传运行类型。当前专属能力边界见[微信小游戏运行](./Mini-Game.md)。

| 分类          | API 名称                         | Android | iOS | Harmony | Web |
| ------------- | -------------------------------- | ------- | --- | ------- | --- |
| 地图          | createMapContext                 | ✓       | ✓   | ✓       | ✓   |
| 基础          | env                              | ✓       | ✓   | ✓       | ✓   |
| 文件          | getFileSystemManager             | ✓       | ✓   | ✓       | ✓   |
|               | FileSystemManager.saveFile       | ✓       | ✓   | ✓       | ✓   |
|               | openDocument                     | ✓       | ✓   | ✓       | ✗   |
| 基础 - 应用事件 | onError                         | ✓       | ✓   | ✓       | ✓   |
|               | offError                         | ✓       | ✓   | ✓       | ✓   |
|               | onAppShow                        | ✓       | ✓   | ✓       | ✓   |
|               | offAppShow                       | ✓       | ✓   | ✓       | ✓   |
|               | onAppHide                        | ✓       | ✓   | ✓       | ✓   |
|               | offAppHide                       | ✓       | ✓   | ✓       | ✓   |
| 基础 - 小游戏生命周期 | onShow                       | ✓       | ✓   | ✓       | ✓   |
|               | offShow                          | ✓       | ✓   | ✓       | ✓   |
|               | onHide                           | ✓       | ✓   | ✓       | ✓   |
|               | offHide                          | ✓       | ✓   | ✓       | ✓   |
|               | canIUse                          | ✓       | ✓   | ✓       | ✗   |
| 基础 - 更新   | getUpdateManager                 | ✓       | ✓   | ✓       | ✓   |
| 基础 - 系统   | openSystemBluetoothSetting       | ✓       | ✗   | ✗       | ✗   |
|               | getWindowInfo                    | ✓       | ✓   | ✓       | ✗   |
|               | getSystemSetting                 | ✓       | ✓   | ✓       | ✗   |
|               | getSystemInfoSync                | ✓       | ✓   | ✓       | ✗   |
|               | getSystemInfoAsync               | ✓       | ✓   | ✓       | ✓   |
|               | getSystemInfo                    | ✓       | ✓   | ✓       | ✗   |
|               | getAppBaseInfo                   | ✓       | ✓   | ✓       | ✓   |
|               | getDeviceInfo                    | ✓       | ✓   | ✓       | ✓   |
|               | onThemeChange                    | ✓       | ✓   | ✓       | ✓   |
|               | offThemeChange                   | ✓       | ✓   | ✓       | ✓   |
| 设备 - 蓝牙   | openBluetoothAdapter             | ✓       | ✓   | ✓       | ✗   |
|               | closeBluetoothAdapter            | ✓       | ✓   | ✓       | ✗   |
|               | getBluetoothAdapterState         | ✓       | ✓   | ✓       | ✗   |
|               | startBluetoothDevicesDiscovery   | ✓       | ✓   | ✓       | ✗   |
|               | stopBluetoothDevicesDiscovery    | ✓       | ✓   | ✓       | ✗   |
|               | getBluetoothDevices              | ✓       | ✓   | ✓       | ✗   |
|               | getConnectedBluetoothDevices     | ✓       | ✓   | ✓       | ✗   |
|               | onBluetoothAdapterStateChange    | ✓       | ✓   | ✓       | ✗   |
|               | offBluetoothAdapterStateChange   | ✓       | ✓   | ✓       | ✗   |
|               | onBluetoothDeviceFound           | ✓       | ✓   | ✓       | ✗   |
|               | offBluetoothDeviceFound          | ✓       | ✓   | ✓       | ✗   |
| 设备 - 低功耗蓝牙 | createBLEConnection             | ✓       | ✓   | ✓       | ✗   |
|               | closeBLEConnection              | ✓       | ✓   | ✓       | ✗   |
|               | getBLEDeviceServices            | ✓       | ✓   | ✓       | ✗   |
|               | getBLEDeviceCharacteristics     | ✓       | ✓   | ✓       | ✗   |
|               | readBLECharacteristicValue      | ✓       | ✓   | ✓       | ✗   |
|               | writeBLECharacteristicValue     | ✓       | ✓   | ✓       | ✗   |
|               | notifyBLECharacteristicValueChange | ✓    | ✓   | ✓       | ✗   |
|               | getBLEDeviceRSSI                | ✓       | ✓   | ✓       | ✗   |
|               | setBLEMTU                       | ✓       | ✗   | ✓       | ✗   |
|               | getBLEMTU                       | ✓       | ✓   | ✓       | ✗   |
|               | onBLEConnectionStateChange      | ✓       | ✓   | ✓       | ✗   |
|               | offBLEConnectionStateChange     | ✓       | ✓   | ✓       | ✗   |
|               | onBLECharacteristicValueChange | ✓       | ✓   | ✓       | ✗   |
|               | offBLECharacteristicValueChange | ✓      | ✓   | ✓       | ✗   |
|               | onBLEMTUChange                  | ✓       | ✓   | ✓       | ✗   |
|               | offBLEMTUChange                 | ✓       | ✓   | ✓       | ✗   |
|               | isBluetoothDevicePaired         | ✓       | ✗   | ✗       | ✗   |
|               | makeBluetoothPair               | ✓       | ✗   | ✗       | ✗   |
| 路由          | reLaunch                         | ✓       | ✓   | ✓       | ✓   |
|               | redirectTo                       | ✓       | ✓   | ✓       | ✓   |
|               | navigateTo                       | ✓       | ✓   | ✓       | ✓   |
|               | navigateBack                     | ✓       | ✓   | ✓       | ✓   |
|               | navigateToMiniProgram            | ✓       | ✓   | ✓       | ✓   |
|               | navigateBackMiniProgram          | ✓       | ✓   | ✓       | ✓   |
|               | exitMiniProgram                  | ✓       | ✓   | ✓       | ✓   |
|               | restartMiniProgram               | ✓       | ✓   | ✓       | ✓   |
| 界面 - 交互   | showToast                        | ✓       | ✓   | ✓       | ✓   |
|               | showModal                        | ✓       | ✓   | ✓       | ✓   |
|               | showLoading                      | ✓       | ✓   | ✓       | ✓   |
|               | showActionSheet                  | ✓       | ✓   | ✓       | ✓   |
|               | hideToast                        | ✓       | ✓   | ✓       | ✓   |
|               | hideLoading                      | ✓       | ✓   | ✓       | ✓   |
| 界面 - 导航栏 | setNavigationBarTitle            | ✓       | ✓   | ✓       | ✓   |
|               | setNavigationBarColor            | ✓       | ✓   | ✓       | ✓   |
| 界面 - 滚动   | pageScrollTo                     | ✓       | ✓   | ✓       | ✓   |
| 界面 - 菜单   | getMenuButtonBoundingClientRect  | ✓       | ✓   | ✓       | ✓   |
|               | onMenuButtonBoundingClientRectWeightChange | ✓ | ✓ | ✓ | ✓ |
|               | offMenuButtonBoundingClientRectWeightChange | ✓ | ✓ | ✓ | ✓ |
| 界面 - 自定义组件 | nextTick                       | ✓       | ✓   | ✓       | ✓   |
| 界面 - 动画   | createAnimation                  | ✓       | ✓   | ✓       | ✓   |
| 界面 - 字体   | loadFontFace                     | ✓       | ✓   | ✓       | ✓（网络字体） |
| 界面 - Canvas | createCanvasContext              | ✓       | ✓   | ✓       | ✓   |
|               | createOffscreenCanvas            | ✓       | ✓   | ✓       | ✓   |
|               | createCanvas                     | ✓       | ✓   | ✓       | ✓   |
|               | createImage                      | ✓       | ✓   | ✓       | ✓   |
|               | canvasGetImageData               | ✓       | ✓   | ✓       | ✓   |
|               | canvasPutImageData               | ✓       | ✓   | ✓       | ✓   |
|               | canvasToTempFilePath             | ✓       | ✓   | ✓       | ✓   |
| 设备 - 小游戏触摸 | onTouchStart                   | ✓       | ✓   | ✓       | ✓   |
|               | offTouchStart                    | ✓       | ✓   | ✓       | ✓   |
|               | onTouchMove                      | ✓       | ✓   | ✓       | ✓   |
|               | offTouchMove                     | ✓       | ✓   | ✓       | ✓   |
|               | onTouchEnd                       | ✓       | ✓   | ✓       | ✓   |
|               | offTouchEnd                      | ✓       | ✓   | ✓       | ✓   |
|               | onTouchCancel                    | ✓       | ✓   | ✓       | ✓   |
|               | offTouchCancel                   | ✓       | ✓   | ✓       | ✓   |
| WXML          | createSelectorQuery              | ✓       | ✓   | ✓       | ✓   |
|               | createIntersectionObserver       | ✓       | ✓   | ✓       | ✓   |
| 网络          | request                          | ✓       | ✓   | ✓       | ✓   |
|               | downloadFile                     | ✓       | ✓   | ✓       | ✗   |
| 网络 - 上传   | uploadFile                       | ✓       | ✓   | ✓       | ✗   |
|               | UploadTask.abort                 | ✓       | ✓   | ✓       | ✗   |
|               | UploadTask.onProgressUpdate      | ✓       | ✓   | ✓       | ✗   |
|               | UploadTask.offProgressUpdate     | ✓       | ✓   | ✓       | ✗   |
|               | UploadTask.onHeadersReceived     | ✓       | ✓   | ✓       | ✗   |
|               | UploadTask.offHeadersReceived    | ✓       | ✓   | ✓       | ✗   |
| 网络 - mDNS 局域网发现 | startLocalServiceDiscovery      | ✓       | ✓   | ✓       | ✗   |
|               | stopLocalServiceDiscovery         | ✓       | ✓   | ✓       | ✗   |
|               | onLocalServiceDiscoveryStop       | ✓       | ✓   | ✓       | ✗   |
|               | offLocalServiceDiscoveryStop      | ✓       | ✓   | ✓       | ✗   |
|               | onLocalServiceFound               | ✓       | ✓   | ✓       | ✗   |
|               | offLocalServiceFound              | ✓       | ✓   | ✓       | ✗   |
|               | onLocalServiceLost                | ✓       | ✓   | ✓       | ✗   |
|               | offLocalServiceLost               | ✓       | ✓   | ✓       | ✗   |
|               | onLocalServiceResolveFail         | ✓       | ✓   | ✓       | ✗   |
|               | offLocalServiceResolveFail        | ✓       | ✓   | ✓       | ✗   |
| 网络 - UDP    | createUDPSocket                   | ✓       | ✓   | ✓       | ✗   |
|               | UDPSocket.bind                    | ✓       | ✓   | ✓       | ✗   |
|               | UDPSocket.close                   | ✓       | ✓   | ✓       | ✗   |
|               | UDPSocket.connect                 | ✓       | ✓   | ✓       | ✗   |
|               | UDPSocket.send                    | ✓       | ✓   | ✓       | ✗   |
|               | UDPSocket.write                   | ✓       | ✓   | ✓       | ✗   |
|               | UDPSocket.setTTL                  | ✓       | ✓   | ✓       | ✗   |
|               | UDPSocket.onClose                 | ✓       | ✓   | ✓       | ✗   |
|               | UDPSocket.offClose                | ✓       | ✓   | ✓       | ✗   |
|               | UDPSocket.onError                 | ✓       | ✓   | ✓       | ✗   |
|               | UDPSocket.offError                | ✓       | ✓   | ✓       | ✗   |
|               | UDPSocket.onListening             | ✓       | ✓   | ✓       | ✗   |
|               | UDPSocket.offListening            | ✓       | ✓   | ✓       | ✗   |
|               | UDPSocket.onMessage               | ✓       | ✓   | ✓       | ✗   |
|               | UDPSocket.offMessage              | ✓       | ✓   | ✓       | ✗   |
| 网络 - TCP 客户端 | createTCPSocket                | ✓       | ✓   | ✓       | ✗   |
|               | TCPSocket.bindWifi                | ✓       | ✗   | ✗       | ✗   |
|               | TCPSocket.close                   | ✓       | ✓   | ✓       | ✗   |
|               | TCPSocket.connect                 | ✓       | ✓   | ✓       | ✗   |
|               | TCPSocket.write                   | ✓       | ✓   | ✓       | ✗   |
|               | TCPSocket.onBindWifi              | ✓       | ✗   | ✗       | ✗   |
|               | TCPSocket.offBindWifi             | ✓       | ✗   | ✗       | ✗   |
|               | TCPSocket.onClose                 | ✓       | ✓   | ✓       | ✗   |
|               | TCPSocket.offClose                | ✓       | ✓   | ✓       | ✗   |
|               | TCPSocket.onConnect               | ✓       | ✓   | ✓       | ✗   |
|               | TCPSocket.offConnect              | ✓       | ✓   | ✓       | ✗   |
|               | TCPSocket.onError                 | ✓       | ✓   | ✓       | ✗   |
|               | TCPSocket.offError                | ✓       | ✓   | ✓       | ✗   |
|               | TCPSocket.onMessage               | ✓       | ✓   | ✓       | ✗   |
|               | TCPSocket.offMessage              | ✓       | ✓   | ✓       | ✗   |
| 网络 - WebSocket | connectSocket                    | ✓       | ✓   | ✓       | ✓   |
|               | sendSocketMessage                | ✓       | ✓   | ✓       | ✓   |
|               | closeSocket                      | ✓       | ✓   | ✓       | ✓   |
|               | onSocketOpen                     | ✓       | ✓   | ✓       | ✓   |
|               | onSocketMessage                  | ✓       | ✓   | ✓       | ✓   |
|               | onSocketError                    | ✓       | ✓   | ✓       | ✓   |
|               | onSocketClose                    | ✓       | ✓   | ✓       | ✓   |
|               | SocketTask.send                  | ✓       | ✓   | ✓       | ✓   |
|               | SocketTask.close                 | ✓       | ✓   | ✓       | ✓   |
|               | SocketTask.onOpen                | ✓       | ✓   | ✓       | ✓   |
|               | SocketTask.onMessage             | ✓       | ✓   | ✓       | ✓   |
|               | SocketTask.onError               | ✓       | ✓   | ✓       | ✓   |
|               | SocketTask.onClose               | ✓       | ✓   | ✓       | ✓   |
| 数据缓存      | setStorageSync                   | ✓       | ✓   | ✓       | ✗   |
|               | getStorageSync                   | ✓       | ✓   | ✓       | ✗   |
|               | removeStorageSync                | ✓       | ✓   | ✓       | ✗   |
|               | clearStorageSync                 | ✓       | ✓   | ✓       | ✗   |
|               | setStorage                       | ✓       | ✓   | ✓       | ✓   |
|               | getStorage                       | ✓       | ✓   | ✓       | ✓   |
|               | removeStorage                    | ✓       | ✓   | ✓       | ✓   |
|               | clearStorage                     | ✓       | ✓   | ✓       | ✓   |
|               | getStorageInfoSync               | ✓       | ✓   | ✓       | ✗   |
|               | getStorageInfo                   | ✓       | ✓   | ✓       | ✓   |
| 媒体 - 图片   | saveImageToPhotosAlbum           | ✓       | ✓   | ✓       | ✗   |
|               | previewImage                     | ✓       | ✓   | ✓       | ✗   |
|               | getImageInfo                     | ✓       | ✓   | ✓       | ✓   |
|               | previewMedia                     | ✓       | ✓   | ✓       | ✓   |
|               | compressImage                    | ✓       | ✓   | ✓       | ✗   |
|               | chooseImage                      | ✓       | ✓   | ✓       | ✗   |
|               | chooseMessageFile                | ✓       | ✓   | ✓       | ✗   |
| 媒体 - 视频   | chooseMedia                      | ✓       | ✓   | ✓       | ✗   |
|               | chooseVideo                      | ✓       | ✓   | ✓       | ✓   |
|               | getVideoInfo                     | ✓       | ✓   | ✓       | ✓   |
|               | saveVideoToPhotosAlbum           | ✓       | ✓   | ✓       | ✗   |
|               | compressVideo                    | ✓       | ✓   | ✓       | ✗   |
|               | createVideoDecoder               | ✓       | ✓   | ✓       | ✓   |
|               | VideoDecoder.start               | ✓       | ✓   | ✓       | ✓   |
|               | VideoDecoder.seek                | ✓       | ✓   | ✓       | ✓   |
|               | VideoDecoder.stop                | ✓       | ✓   | ✓       | ✓   |
|               | VideoDecoder.remove              | ✓       | ✓   | ✓       | ✓   |
|               | VideoDecoder.getFrameData        | ✓       | ✓   | ✓       | ✓   |
|               | VideoDecoder.on                  | ✓       | ✓   | ✓       | ✓   |
|               | VideoDecoder.off                 | ✓       | ✓   | ✓       | ✓   |
| 媒体 - 相机   | createCameraContext              | ✓       | ✗   | ✗       | ✗   |
|               | CameraContext.takePhoto          | ✓       | ✗   | ✗       | ✗   |
|               | CameraContext.zoom               | ✓       | ✗   | ✗       | ✗   |
| 媒体 - 音频   | createInnerAudioContext          | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.play           | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.pause          | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.stop           | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.seek           | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.destroy        | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.onCanplay      | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.offCanplay     | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.onPlay         | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.offPlay        | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.onPause        | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.offPause       | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.onStop         | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.offStop        | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.onEnded        | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.offEnded       | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.onTimeUpdate   | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.offTimeUpdate  | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.onError        | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.offError       | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.onWaiting      | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.offWaiting     | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.onSeeking      | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.offSeeking     | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.onSeeked       | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.offSeeked      | ✓       | ✗   | ✗       | ✗   |
|               | InnerAudioContext.onLoadedmetadata | ✓     | ✗   | ✗       | ✗   |
|               | InnerAudioContext.offLoadedmetadata | ✓    | ✗   | ✗       | ✗   |
|               | getRecorderManager               | ✓       | ✗   | ✗       | ✗   |
|               | RecorderManager.start            | ✓       | ✗   | ✗       | ✗   |
|               | RecorderManager.pause            | ✓       | ✗   | ✗       | ✗   |
|               | RecorderManager.resume           | ✓       | ✗   | ✗       | ✗   |
|               | RecorderManager.stop             | ✓       | ✗   | ✗       | ✗   |
|               | RecorderManager.onStart          | ✓       | ✗   | ✗       | ✗   |
|               | RecorderManager.offStart         | ✓       | ✗   | ✗       | ✗   |
|               | RecorderManager.onPause          | ✓       | ✗   | ✗       | ✗   |
|               | RecorderManager.offPause         | ✓       | ✗   | ✗       | ✗   |
|               | RecorderManager.onStop           | ✓       | ✗   | ✗       | ✗   |
|               | RecorderManager.offStop          | ✓       | ✗   | ✗       | ✗   |
|               | RecorderManager.onError          | ✓       | ✗   | ✗       | ✗   |
|               | RecorderManager.offError         | ✓       | ✗   | ✗       | ✗   |
|               | RecorderManager.onInterruptionBegin | ✓    | ✗   | ✗       | ✗   |
|               | RecorderManager.offInterruptionBegin | ✓    | ✗   | ✗       | ✗   |
|               | RecorderManager.onInterruptionEnd | ✓       | ✗   | ✗       | ✗   |
|               | RecorderManager.offInterruptionEnd | ✓      | ✗   | ✗       | ✗   |
| 开放接口 - 授权 | getSetting                     | ✓       | ✓   | ✓       | ✓   |
|               | openSetting                      | ✓       | ✓   | ✓       | ✗   |
|               | authorize                        | ✓       | ✓   | ✓       | ✓   |
|               | requestSubscribeMessage          | ✓       | ✓   | ✗       | ✗   |
| 设备 - 联系人 | chooseContact                    | ✓       | ✓   | ✓       | ✗   |
|               | addPhoneContact                  | ✓       | ✓   | ✓       | ✗   |
| 设备 - 剪贴板 | setClipboardData                 | ✓       | ✓   | ✓       | ✓   |
|               | getClipboardData                 | ✓       | ✓   | ✓       | ✓   |
| 设备 - 震动   | vibrateShort                     | ✓       | ✓   | ✓       | ✗   |
|               | vibrateLong                      | ✓       | ✓   | ✓       | ✗   |
| 设备 - 加速度计 | onAccelerometerChange          | ✓       | ✗   | ✗       | ✓   |
|               | offAccelerometerChange           | ✓       | ✗   | ✗       | ✓   |
|               | startAccelerometer               | ✓       | ✗   | ✗       | ✓   |
|               | stopAccelerometer                | ✓       | ✗   | ✗       | ✓   |
| 设备 - 罗盘   | onCompassChange                  | ✓       | ✗   | ✗       | ✓   |
|               | offCompassChange                 | ✓       | ✗   | ✗       | ✓   |
|               | startCompass                     | ✓       | ✗   | ✗       | ✓   |
|               | stopCompass                      | ✓       | ✗   | ✗       | ✓   |
| 设备 - 陀螺仪 | onGyroscopeChange                | ✓       | ✗   | ✗       | ✓   |
|               | offGyroscopeChange               | ✓       | ✗   | ✗       | ✓   |
|               | startGyroscope                   | ✓       | ✗   | ✗       | ✓   |
|               | stopGyroscope                    | ✓       | ✗   | ✗       | ✓   |
| 设备 - 设备方向 | onDeviceMotionChange           | ✓       | ✗   | ✗       | ✓   |
|               | offDeviceMotionChange            | ✓       | ✗   | ✗       | ✓   |
|               | startDeviceMotionListening       | ✓       | ✗   | ✗       | ✓   |
|               | stopDeviceMotionListening        | ✓       | ✗   | ✗       | ✓   |
| 设备 - 键盘   | hideKeyboard                     | ✓       | ✓   | ✓       | ✗   |
| 设备 - 网络   | getNetworkType                   | ✓       | ✓   | ✓       | ✓   |
|               | onNetworkStatusChange            | ✓       | ✓   | ✓       | ✓   |
|               | offNetworkStatusChange           | ✓       | ✓   | ✓       | ✓   |
| 设备 - 电话   | makePhoneCall                    | ✓       | ✓   | ✓       | ✗   |
| 设备 - 扫码   | scanCode                         | ✓       | ✓   | ✓       | ✗   |
| 设备 - 屏幕   | onUserCaptureScreen              | ✗       | ✗   | ✓       | ✗   |
|               | offUserCaptureScreen             | ✗       | ✗   | ✓       | ✗   |
|               | setKeepScreenOn                  | ✓       | ✓   | ✓       | ✓   |
| 第三方扩展    | extBridge                        | ✓       | ✓   | ✓       | ✓   |
|               | extOnBridge                      | ✓       | ✓   | ✓       | ✓   |
|               | extOffBridge                     | ✓       | ✓   | ✓       | ✓   |

补充说明：

- 兼容性确认按完整链路验收：service 公开入口、目标平台注册与参数/返回契约、持续事件的多监听/注销语义、权限与资源销毁、文档行以及 compiler 兼容性基线必须一起核对。service 中存在入口不代表四个平台都已完成容器实现；反过来，表中暂时缺行也不代表 native 已有实现不存在。`scanCode` 就是一次“原生三端已实现、表格漏登记”的存量审计结果。
- `requestSubscribeMessage`（一次性模板消息订阅）只提供微信兼容的 **API 面**：service 入口 + Android / iOS 容器的参数校验与结果映射（成功形状 `{errMsg:'requestSubscribeMessage:ok', [tmplId]: 'accept'|'reject'|'ban'|'filter'}`，单次最多 5 个模板 id；非用户点击态由宿主判定，返回 `fail`）。订阅面板、订阅记账与通知投递都不在 Dimina，宿主需注册 `dsh-notify` 扩展提供 `showSubscribePanel` / `getSubscribeState`；无宿主时该 API 明确返回 `fail`，不伪造订阅结果。
- `getSetting` 响应新增 `subscriptionsSetting`：`{mainSwitch: bool, itemSettings: {[tmplId]: 'accept'|'reject'}}`，同样是**宿主依赖**能力（由 `dsh-notify` 扩展的 `getSubscribeState` 提供），`mainSwitch` 是用户级总开关、`itemSettings` 是模板级状态；宿主未注册或查询失败时回落默认值 `{mainSwitch: true, itemSettings: {}}`，不影响 `authSetting`。读取 `subscriptionsSetting` 不需要单独的 API 名，仍走 `getSetting`。
- Web 的 `authorize` 当前支持浏览器可请求的相机、麦克风和定位 scope；浏览器无法打开系统应用权限页，因此 `openSetting` 明确不支持。Web 的 `chooseVideo` 返回会话期 `blob:` 临时路径；视频相册写入和编码压缩没有浏览器等价系统能力，`saveVideoToPhotosAlbum`、`compressVideo` 明确不支持。
- `compressVideo` 的精细编码参数受平台编码器能力约束：Android 和 HarmonyOS 会请求目标码率/分辨率，iOS 依据 `quality`/`resolution` 选择系统导出预设；编码器可能降级参数，但不会用原文件复制冒充压缩结果。
- `createVideoDecoder` 提供后台逐帧解码、同步 RGBA 取帧、异步控制和 `start` / `stop` / `seek` / `ended` 事件；编码格式受系统解码器限制，三端真机播放仍需验收；Web 需安全上下文、OffscreenCanvas 和 WebCodecs，并在 start 时检查 MP4 编码支持。`bufferchange` 和音轨暂不支持。接入与 libpag 的 Wasm 能力边界见[视频解码说明](./VideoDecoder.md)。
- 音频接口本轮 service 层已提供 `createInnerAudioContext` / `getRecorderManager` 入口，原生侧目前仅 Android 落地（`InnerAudio.*` / `Recorder.*` wire 通道），iOS / Harmony / Web 待后续轮接入；`RecorderManager` 仅支持 aac / wav 两种格式，`onFrameRecorded` 暂未接入。
- 传感器四通道（加速度计 / 罗盘 / 陀螺仪 / 设备方向）本轮 service 层提供 16 个入口，wire 契约三方一致：`onXxxChange` 的 `success` 是常驻回调 id（同一函数重复 on 拿同一 id，宿主幂等登记），`offXxxChange` 带 id 摘单个、不带 id 摘全部，`start` 带 `interval`（`game`=20ms / `ui`=60ms / `normal`=200ms）由容器负责节流，`onXxxChange` 隐式激活采样无需先 `start`。数据形状对齐微信：加速度计 `{x,y,z}` g（微信官方单位；宿主内部把传感器原生 m/s² 按 9.80665 换算成 g 后上报，静止竖握 y≈+1）、罗盘 `{direction,accuracy}`（0-360，正北 0）、陀螺仪 `{x,y,z}` rad/s、设备方向 `{alpha,beta,gamma}` 角度。Android 用 SensorManager 落地；Web 容器用 DeviceMotion/DeviceOrientation 真实源实现——**Web 容器提供 `?sensorPanel=1` 调试面板**（URL 参数显式开启，生产构建可用）：右下角抽屉按通道分区，滑杆 / 「摇一摇」/「重力翻转」/ 罗盘拖盘与自动旋转 / 「自动摆动」正弦波动向四个通道注入数值，注入与真实源走同一条回点火链路，面板开启时优先于 DOM 事件源；桌面浏览器无这两类事件时静默降级、API 面照常回执。iOS / Harmony 待后续轮接入。
- 全局 `WXWebAssembly` 提供 libpag 4.5.85 所需的真实 Wasm 执行，包含同步 imports / exports、线性内存扩容、Table 取函数及包内 Brotli 加载；通过 `wx.canIUse('WXWebAssembly')` 检查。iOS 需要系统 JavaScriptCore 支持 ArrayBuffer 分离（iOS 17.4+）。它不属于 `wx` 对象上的方法，支持范围和接入方式见 [WXWebAssembly](./WXWebAssembly.md)。
- `getUpdateManager` 只负责更新状态通知和重启入口，包下载、校验和动态下发流程请参考[小程序包更新说明](./MiniProgram-Update.md)。
- `chooseMessageFile` 在 Android、iOS 和 HarmonyOS 上使用系统文件选择器。宿主无法访问微信会话记录，因此 `time` 返回文件修改时间（取不到时为选择时间），不是微信会话发送时间；选中文件会先复制到当前小程序的临时沙箱并返回 `difile://` 路径。
- `FileSystemManager.saveFile` 会把临时文件保存到当前小程序隔离的 `wx.env.USER_DATA_PATH`。Web 端使用浏览器 Origin Private File System，要求安全上下文且 `tempFilePath` 必须是当前页面可读取的 URL；不支持时通过 `fail` 明确返回错误。
- `openDocument` 支持 `doc`、`docx`、`xls`、`xlsx`、`ppt`、`pptx` 和 `pdf`。Android 调用已安装的系统文档应用，iOS 使用 Quick Look，HarmonyOS 使用 PreviewKit；系统没有可用预览器或文件不可读时会走 `fail`。iOS 会按 `showMenu` 尽量隐藏或显示 Quick Look 操作入口；Android 与 HarmonyOS 的菜单由系统预览器决定，无法保证与微信客户端完全一致。
- `uploadFile` 在 Android、iOS 和 HarmonyOS 上同步返回 `UploadTask`，支持 `abort`、上传进度和响应头监听；Web 暂不支持。基础上传参数 `url`、`filePath`、`name`、`header`、`formData`、`timeout` 已对齐。`enableHttp2`、`enableQuic`、`enableProfile` 的平台加速或性能信息暂不保证。
- HarmonyOS 系统 socket 的绑定接口本身是异步的；`UDPSocket.bind()` 未指定端口时会先选定并同步返回一个临时端口，最终绑定成功以 `onListening` 为准，端口冲突等失败通过 `onError` 返回。Android 与 iOS 会直接返回内核实际绑定的端口。

## 第三方扩展 Bridge

第三方扩展 Bridge 允许宿主向小程序暴露自定义能力，小程序通过 `wx.extBridge`、`wx.extOnBridge`、`wx.extOffBridge` 三个 API 与之通信，无需修改框架核心代码。

### 通信模型

```
小程序 JS
  │  wx.extBridge / wx.extOnBridge / wx.extOffBridge
  ▼
Service 逻辑层（JS）
  │  invokeAPI → container
  ▼
Container（Android / iOS / Harmony / Web）
  │  路由到已注册的 ExtModuleHandler
  ▼
宿主扩展模块
```

### wx.extBridge

**用途**：向指定宿主扩展模块发起一次性调用，支持异步回调。

**参数**

| 参数       | 类型     | 必填 | 说明                         |
|------------|----------|------|------------------------------|
| `module`   | string   | 是   | 目标模块名，须与宿主注册时一致 |
| `event`    | string   | 是   | 事件名称                     |
| `data`     | object   | 否   | 传递给模块的参数，默认 `{}`   |
| `success`  | function | 否   | 调用成功的回调                |
| `fail`     | function | 否   | 调用失败的回调                |
| `complete` | function | 否   | 调用结束（无论成功/失败）的回调 |

**示例**

```js
wx.extBridge({
  module: 'UserModule',
  event: 'getUserInfo',
  data: { uid: '001' },
  success(res) {
    console.log('用户信息：', res)
  },
  fail(err) {
    console.error('获取失败：', err.errMsg)
  },
})
```

### wx.extOnBridge

**用途**：订阅宿主扩展模块的持续事件推送（如传感器数据、登录状态变化等）。每次事件触发时 `callBack` 都会被调用，直到主动调用 `wx.extOffBridge` 或小程序销毁为止。

> **注意**：`module` 不能为空，也不能为保留名 `DMServiceBridgeModule`。

**参数**

| 参数        | 类型     | 必填 | 说明                             |
|-------------|----------|------|----------------------------------|
| `module`    | string   | 是   | 目标模块名                       |
| `event`     | string   | 是   | 事件名称                         |
| `callBack`  | function | 是   | 每次事件推送时触发的回调函数      |
| `isSustain` | boolean  | 否   | 是否持续订阅，默认 `true`         |

**示例**

```js
wx.extOnBridge({
  module: 'SensorModule',
  event: 'onAccelerometer',
  callBack(res) {
    console.log('加速度数据：', res)
  },
})
```

### wx.extOffBridge

**用途**：取消 `wx.extOnBridge` 建立的持续订阅。

> **注意**：`module` 不能为空，也不能为保留名 `DMServiceBridgeModule`。

**参数**

| 参数     | 类型   | 必填 | 说明       |
|----------|--------|------|------------|
| `module` | string | 是   | 目标模块名 |
| `event`  | string | 是   | 事件名称   |

**示例**

```js
wx.extOffBridge({
  module: 'SensorModule',
  event: 'onAccelerometer',
})
```

### 宿主接入：注册扩展模块

宿主只需调用对应平台的注册 API，实现一个处理函数即可。同一个处理函数同时承载 `extBridge`（一次性）和 `extOnBridge`（持续订阅）两种场景：

- **一次性调用**：执行后调用 `success` / `fail`，函数返回 `void` / `null` / `nil`。
- **持续订阅**：启动事件监听，**返回取消函数**；框架在 `extOffBridge` 或小程序销毁时自动调用。

宿主处理器需要自行校验 `module`、`event` 和 `data`，并在调用敏感能力前完成权限与业务身份检查。不要把任意方法反射或文件路径直接暴露给小程序。

#### Web 扩展模块

以下示例针对仓库内 Web 容器；`@dimina/container` 当前是私有 workspace 包，外部宿主需要提供等价的注册入口。

```js
import { AppManager } from '@dimina/container'

AppManager.registerExtModule('UserModule', ({ event, data, success, fail }) => {
  if (event === 'getUserInfo') {
    // 一次性调用
    fetchUser(data.uid).then(res => success(res)).catch(err => fail({ errMsg: err.message }))
    return  // 无需返回取消函数
  }

  if (event === 'onStatusChange') {
    // 持续订阅：返回取消函数
    const timer = setInterval(() => success({ status: getStatus() }), 1000)
    return () => clearInterval(timer)
  }

  fail({ errMsg: `UserModule: unknown event "${event}"` })
})
```

#### Android 扩展模块

```kotlin
Dimina.getInstance().registerExtModule("UserModule") { event, data, callback ->
    when (event) {
        "getUserInfo" -> {
            val uid = data.optString("uid")
            val info = fetchUserSync(uid)          // 同步或异步均可
            callback.onSuccess(JSONObject().apply {
                put("name", info.name)
                put("uid", info.uid)
            })
            null  // 一次性调用，无需取消函数
        }
        "onStatusChange" -> {
            // 持续订阅：返回取消订阅的 Runnable
            val job = statusObserver.observe { status ->
                callback.onSuccess(JSONObject().apply { put("status", status) })
            }
            Runnable { job.cancel() }
        }
        else -> {
            callback.onFail(JSONObject().apply {
                put("errMsg", "UserModule: unknown event \"$event\"")
            })
            null
        }
    }
}
```

#### Harmony 扩展模块

```ts
import { DMPMap } from '@dimina/dimina'

app.registerExtModule('UserModule', (event, data, callback) => {
  if (event === 'getUserInfo') {
    // 一次性调用
    const uid = data.get('uid') as string
    fetchUser(uid).then(info => {
      callback.onSuccess(new DMPMap({ name: info.name, uid: info.uid }))
    }).catch(err => {
      callback.onFail(new DMPMap({ errMsg: err.message }))
    })
    return null  // 一次性调用，无需取消函数
  }

  if (event === 'onStatusChange') {
    // 持续订阅：返回取消函数
    const timer = setInterval(() => {
      callback.onSuccess(new DMPMap({ status: getStatus() }))
    }, 1000)
    return () => clearInterval(timer)
  }

  callback.onFail(new DMPMap({ errMsg: `UserModule: unknown event "${event}"` }))
  return null
})
```

#### iOS 扩展模块

```swift
DMPAppManager.sharedInstance().registerExtModule("UserModule") { event, data, callback in
    switch event {
    case "getUserInfo":
        let uid = data["uid"] as? String ?? ""
        fetchUser(uid: uid) { info in
            callback.onSuccess(DMPMap(["name": info.name, "uid": info.uid]))
        }
        return nil  // 一次性调用

    case "onStatusChange":
        // 持续订阅：返回取消闭包
        let token = statusObserver.observe { status in
            callback.onSuccess(DMPMap(["status": status]))
        }
        return { statusObserver.remove(token) }

    default:
        callback.onFail(DMPMap(["errMsg": "UserModule: unknown event \"\(event)\""]))
        return nil
    }
}
```

### 生命周期说明

| 时机                   | 行为                                       |
|------------------------|--------------------------------------------|
| `wx.extOnBridge` 调用  | 框架调用宿主处理函数，保存返回的取消函数      |
| `wx.extOffBridge` 调用 | 框架执行取消函数，清除订阅记录               |
| 重复订阅同一事件        | 框架自动先取消旧订阅，再建立新订阅           |
| 小程序销毁             | 框架执行所有未取消的订阅的取消函数，防止泄漏  |

### 宿主扩展模块：dshObjDetect（原生摄像头 + AI 物体识别）

容器 SDK 内置扩展模块 `dsh-objdetect`（Android，`com.didi.dimina.ext.objdetect.ObjDetectExtModule`），
推理引擎为 **TFLite Task Library + EfficientDet-Lite0 int8（COCO 80 类细标签）**
（不依赖 GMS，国内可用；Task 初始化失败自动回退 bundled ML Kit 预置模型 5 粗类），
配 CameraX 提供三种能力：
**live**（原生全屏实时识别页）、**photo**（无 UI 单帧识别）与 **attach/detach**
（把检测器直挂页面内嵌 `<camera>` 组件，不开 Activity）。宿主一行注册即启用：

```kotlin
// Application/Dimina.init 之后（demo 宿主与 dsh-Go DiminaPlugin 同款）：
Dimina.getInstance().registerExtModule(
    com.didi.dimina.ext.objdetect.ObjDetectExtModule.MODULE_NAME,  // "dsh-objdetect"
    com.didi.dimina.ext.objdetect.ObjDetectExtModule(),
)
```

#### 一次性调用 wx.extBridge（event = `dshObjDetect`）

请求 `data`：

| 字段         | 类型    | 必填 | 说明                                                            |
|--------------|---------|------|-----------------------------------------------------------------|
| `mode`       | string  | 是   | `live`（原生识别页）/ `photo`（单帧识别）/ `attach`（挂页面相机）/ `detach`（解绑） |
| `maxResults` | number  | 否   | 返回检测数上限，默认 10（Task Library 路径足额生效；仅 bundled ML Kit 回退分支受其 STREAM 上限 5 约束） |
| `classify`   | boolean | 否   | 是否启用分类，默认 `true`（Task Library 路径模型自带分类恒开，此参数仅对 bundled 回退分支生效） |
| `imagePath`  | string  | photo 必填 | 图片路径：`difile://` 临时路径（chooseImage 直传）或调用方沙盒内绝对路径；越界沙盒直接 fail（防逃逸） |
| `cameraId`   | string  | attach/detach 必填 | 页面 `<camera>` 组件 id（wxml 里的 `id` 属性）              |

photo 成功回执（success）：

```json
{
  "code": 0,
  "mode": "photo",
  "width": 1080,
  "height": 1440,
  "detections": [
    { "id": 1, "label": "Food", "labelZh": "食物", "score": 0.87, "box": [120, 80, 640, 720] }
  ]
}
```

live 流程：申请相机运行时权限（拒绝回 fail `dshObjDetect:fail camera permission denied`）
→ 原生全屏竖屏 CameraX 预览 + TFLite Task Library 流式检测（COCO 80 类细标签）+ 原生
overlay 圆角框/标签 + 左上 ✕ + 底部〔定格识别〕。〔定格识别〕/ ✕ / 系统返回都走
「拍定格照 → 单帧识别 → success 回执 → 自动关页」：

```json
{
  "code": 0,
  "mode": "live",
  "snapshotPath": "/data/user/0/<host>/files/dimina-file-system/<appId>/tmp/objdetect_1734...jpg",
  "snapshotDifile": "difile://objdetect_1734...jpg",
  "width": 1080,
  "height": 1440,
  "detections": [ { "id": 1, "label": "cup", "labelZh": "杯子", "labelCn": "杯子", "score": 0.81, "box": [88, 240, 992, 1360] } ]
}
```

- `snapshotPath` 是定格照在**调用方小程序沙盒 temp 根**内的绝对路径（未定格关闭也
  回最近一帧 jpeg + 当时检测，同一形状）。
- `snapshotDifile` 是附加字段：同一文件的虚拟路径，小程序 `<image>`/canvas 2d 可
  直接渲染（拦截只放行 temp/user 两个根）。前缀跟随宿主
  `virtualFilePrefix` 配置（缺省 `difile://`；dsh-go 配置为 `hostfile://` 时回执
  即为 `hostfile://objdetect_...jpg`——回执以实际值为准，勿硬编码 scheme）。
- `box` 一律 `[x0, y0, x1, y1]` 像素坐标，相对回执里的 `width × height`
  （live=定格照像素系，photo=所选图片像素系）。
- 标签：主路 COCO 80 类细标签（`label`=模型英文原文如 `cup`，`labelZh`/`labelCn`
  查 cocoCnMap 给中文如「杯子」，`???` 空槽映射「未知」）；`id` 为帧内序号
  （Task Library 无内置 tracking；bundled ML Kit 回退分支则用稳定 trackingId）；
  无分类结果时标「物体」或「物体#trackingId」。
- 错误统一 `{code:-1, errMsg:"dshObjDetect:fail <原因>"}`。

#### attach/detach：直挂页面 `<camera>` 组件（同层渲染，不开 Activity）

页面内嵌 `<camera>`（Android 同层渲染组件）并触发 `bindinitdone` 后，把流式
检测器直接挂到该组件的常驻 ImageAnalysis 上，画面检测全部发生在页面内：

```js
// 1) 绑定（data.cameraId = <camera> 组件的 id）
wx.extBridge({
  module: 'dsh-objdetect',
  event: 'dshObjDetect',
  data: { mode: 'attach', cameraId: 'cam', maxResults: 10, classify: true },
  success(res) {
    // res = { code: 0, mode: 'attach', cameraId, maxResults, classify }
    // success 后经 dshObjDetectStream 持续推帧（500ms 节流）
  },
  fail(err) { /* cameraId 不存在 / 相机未就绪（权限拒绝或预览停止）回 fail */ },
})

// 2) 解绑（幂等，未知 cameraId 也回 success）
wx.extBridge({
  module: 'dsh-objdetect',
  event: 'dshObjDetect',
  data: { mode: 'detach', cameraId: 'cam' },
})
```

- attach 前提：目标 `<camera>` 已 `bindinitdone` 且正在出流（权限授予、页面可见）；
  页面切后台/隐藏后相机停止，回前台需重新 attach（或由页面 onShow 驱动）。
- 同一 `cameraId` 重复 attach 幂等替换；camera 组件销毁（页面退出/tab 卸载）
  自动解绑，检测器随组件 release 关闭，不泄漏。
- attach 与 live 各自独立：attach 会话不影响 live 页的「至多一个」约束。

#### 持续流 wx.extOnBridge（event = `dshObjDetectStream`）

live 页与 attach 会话运行期间按 500ms 节流推送（`extOnBridge` 不带参数，节流周期
固定为契约默认值）：

```js
wx.extOnBridge({
  module: 'dsh-objdetect',
  event: 'dshObjDetectStream',
  callBack(res) {
    // res = { detections: [{ id, label, labelZh, score, box: [x0,y0,x1,y1] }], width, height, ts }
    // box 为检测帧像素坐标（像素系，与 success 回执一致），相对 width × height 的分析帧
    // 小程序端按 cover 映射换算到预览显示区画框
  },
})
```

live 页关闭或 attach 解绑即源头停流；`wx.extOffBridge` 或小程序销毁时框架退订。

#### 宿主接入与已知限制

- 权限：相机走 Android 运行时权限（页内申请）；容器侧平台权限闸不拦 `dshObjDetect`
  事件（自定义事件名不在 `PermissionGate` 映射表内）。宿主的 `dsh-permissions`
  扩展是 consent 存储读写网关，不承担运行时权限申请。
- 同一时刻至多一个 live 页；重复调用回 fail `dshObjDetect:fail live session busy`。
- Task Library 路径 `maxResults` 默认 10、足额生效；仅 bundled ML Kit 回退分支
  STREAM 上限 5 个物体、标签只有五粗类。
- 同层渲染 `<camera>` 组件已支持（Android，`native/camera`）；live 仍是独立原生页，
  页面内嵌识别走 attach 模式。`<camera>` 组件属性与事件见上文组件列表说明。
- TFLite Task Library + EfficientDet-Lite0 int8 + CameraX 使宿主 APK 增量约 7MB。
- 低特征输入的置信度虚高（2026-12-17 真机实测）：镜头被盖住、画面近乎全黑（像素 p99≈12）
  时，Lite0 仍会持续输出「马克杯 94%」「椅子 84%」这类高置信度假阳性，框位置逐帧稳定。
  attach/live 流的置信度不能单独当作「画面里确实有物体」的依据，业务侧需要结合亮度、
  连续帧一致性或二次确认来过滤；模型侧的缓解（输入亮度门限/低光下的置信度校准）待单独处理。
- `<camera>` 预览的方向与裁切：Android 端按 CameraX `TransformationInfo` 的
  `rotationDegrees`（顺时针）+ `cropRect` 做旋转和 cover 裁切，bind 成功后先用
  `CameraInfo.getSensorRotationDegrees` 兜底转正（防 listener 不回调时画面横躺）。竖屏下
  后摄 rot=90、前摄 rot=270 均已真机验证满宽无黑边。attach 流的检测框按「检测帧 → cover
  映射到容器」换算，与预览同一旋转源；若某设备的 HAL 对前摄预览流做了水平镜像，框会左右
  对调，需在 boxmap 同步翻转——真机实拍前摄时需顺带确认这一点。
- 验证尺子：`TextureView.getBitmap` 不含 `setTransform`（走 layer.copyInto），只能用
  `adb screencap` 或桩画面（`debug.dimina.cameraStub=1`，`debug.dimina.cameraStubRot`
  可设 270 模拟前摄，`debug.dimina.cameraFront=1` 强制绑前摄）判断旋转对错。

#### 推理引擎：COCO 80 类细粒度标签（已切换，格式坑实测结论防重踩）

SDK 已完成 COCO 80 类细粒度标签切换：**主路 TFLite Task Library +
EfficientDet-Lite0 int8**（`assets/efficientdet_lite0_int8.tflite`，Kaggle TF 官方
发布 + tflite-support MetadataWriter 注入 metadata，4,563,075 B，Model Maker
DetectionPostProcess 4 输出格式 + 内嵌 COCO 90 槽 labelmap），`USE_CUSTOM_MODEL=true`。
**注意：Task Library 0.4.4 硬性要求模型带 TFLite Model Metadata**，Kaggle 原生
变体不带（真机实锤 init 报「require TFLite Model Metadata」→ 自动回退 bundled），
上线模型为注入 metadata 后的版本（SHA256 8c87f729…cb4fa）。Task 初始化失败自动
回退 bundled ML Kit（5 粗类 + STREAM tracking），两条 API 的输出经 `ObjDetectResult`
统一中间表示桥接，契约输出同形——回退分支功能完整，只是标签粗细不同。

**为什么必须走 Task Library**：ML Kit `CustomObjectDetector` 只兼容 TF Model Maker
专门导出的 DetectionPostProcess 4 输出 TFLite 模型的 **SSD V1 风格 `[1,1,N,4]`
4D boxes** 输出；EfficientDet-Lite0 的 Model Maker 格式是 `[1,N,4]` 3D boxes，
ML Kit 拒收。以下两类「看起来能用」的公开模型均已实测被 ML Kit 拒
（模拟器 androidTest + 真机复现，异常在 detector 初始化时抛出）：

| 候选模型 | 格式 | 实测结果 |
|---|---|---|
| EfficientDet-Lite0 int8（HF litert-community 镜像，4,602,795 B） | MediaPipe 格式，输出 `[1,N,4]`/`[1,N,C]` 两张量 | ❌ ML Kit 初始化报「expected exactly 4 outputs, found 2」 |
| SSD MobileNet v1 1.0 quant 2018（TF 官方托管，4,183,312 B） | 旧 TOCO 转换输出 3D | ❌ ML Kit 初始化报「got 3D, expected 4D」 |

Task Library 官方支持 EfficientDet-Lite0/1/2 与 SSD MobileNet 系（自动 resize 到
模型输入 320×320，YOLO 系不支持），是 Model Maker 导出格式的正确推理 API。
相机流 YUV_420_888 帧经 odml `MediaMlImageBuilder(image).setRotation()` →
`detect(MlImage)` 官方通路（YUV→RGB 与旋转库内完成）；photo/定格照 Bitmap 走
`TensorImage.fromBitmap` → `detect(TensorImage)`。

换模型/复验格式兼容性：`ObjDetectCustomModelTest`（androidTest）单类跑初始化是
最权威裁判——注意模拟器双 APK instrumentation 有 Task Library native lib 加载
已知限制（相关用例已 @Ignore），真机单 APK 无此问题，真机回归时临时摘牌跑单类：

```
./gradlew :dimina:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.didi.dimina.ext.objdetect.ObjDetectCustomModelTest
```

回退路径复验：临时置 `USE_CUSTOM_MODEL=false` 重打包（bundled ML Kit 5 粗类），
验完切回。bundled 分支 label 语义：`label`=模型原文（Fashion goods 等 5 类），
`labelZh`/`labelCn` 查 cocoCnMap 未命中回退英文原文，无分类结果回退
「物体」或「物体#trackingId」。

换源渠道（仍走 Kaggle/自训 Model Maker 导出）：

1. **Kaggle（需登录）**：`kaggle.com/models/tensorflow/efficientdet/tfLite/lite0-int8`
   —— TF 官方 Model Maker 导出版，mAP 25.69%（Pixel 6 CPU 29.31ms），下载后
   替换 `assets/efficientdet_lite0_int8.tflite`（同步核对 SHA256 与文件大小）。
2. **自训/自导出**：TF Model Maker（`model_maker.object_detection`）以 COCO 预训练
   权重微调后 `model.export(export_dir=..., tflite_filename='efficientdet_lite0_int8.tflite')` 导出。

### 本地文件缓存

Android、iOS、Harmony 的 FileSystemManager 读写、目录操作、Promise/回调用法和容量边界见 [FileSystemManager 本地文件缓存](./FileSystemManager.md)。
