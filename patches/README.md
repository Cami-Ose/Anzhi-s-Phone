# patches/ —— 只存在于编译树里的上游改动

## 为什么需要这个目录

这个仓库里的大部分文件都能一对一同步进编译树（`app/` → `packages/apps/AnzhiOS/`，
`device/bluejay/device.mk` → `device/anzhi/bluejay/device.mk` 等）。但有**几个上游项目**的改动落在
它们自己的文件里，仓库根本没有对应文件可以放——不记下来，别人拿到这份仓库就编不出同一张 ROM。

这里就是那份记录。

## 判据：什么叫「可还原」

**只有一条：`git -C <上游项目> apply --check -R -p1 <补丁>` 干跑通过。**

通过 = 树内现状与补丁逐字吻合，删树重编也能还原回去。

散文式记录不算记录，能跑通的 dry-run 才算。补丁头部声明的行数和正文对不上时，
`git apply` 正反两个方向都会报 `corrupt patch`，所以每份补丁都过这一关。

重生成方式（只读树）：

```bash
git -C <树根>/frameworks/base                 diff -- core/res/res/values/config.xml   > 本目录/那份.patch
git -C <树根>/frameworks/base                 diff -- packages/SystemUI                > 本目录/lockscreen_knobs.patch
git -C <树根>/device/google/bluejay           diff                                       > 本目录/device_google_bluejay.patch
git -C <树根>/hardware/google/pixel-sepolicy  diff                                       > 本目录/hardware_google_pixel-sepolicy.patch
```

## 内容

| 文件 | 对应树内项目 | 改了什么 | 承重？ |
|---|---|---|---|
| `frameworks_base__core_res_config_xml.patch` | `frameworks/base` | `core/res/res/values/config.xml` 的 `config_defaultAssistantAccessComponent`：改成**只留安知一个组件**（多组件串时 NMS 把默认值放进 `ArraySet<ComponentName>`，迭代顺序 = hashCode 升序，配置顺序决定不了胜负）。这是通知助理自动绑定的出厂通道 | 承重（同值也被 overlay 兜着，见下） |
| `frameworks_base__systemui_keyguard_indication_area.patch` | `frameworks/base` | `packages/SystemUI/.../keyguard/ui/view/KeyguardIndicationArea.kt`：在锁屏提示区下方加一条**只读**文字条（不吃触摸、不参与上滑与密码面板手势）。选这个文件的原因：`DefaultIndicationAreaSection.addViews()` 和 `KeyguardViewConfigurator.initializeViews()` **两条装配路径都 new 同一个类**，改一处两边都覆盖 | 承重 |
| `frameworks_base__systemui_lockscreen_knobs.patch` | `frameworks/base` | **锁屏外观 + 灵动弹岛整包**（27 个文件）。<br>**锁屏**：新增 `anzhi/` 包作为读值出口，值存 `Settings.Secure` 的 `anzhi_ls_*`，用 `ContentObserver` 实时生效，默认值即定稿外观。覆盖时钟偏移与缩放、扫描槽、通知卡凹槽、指示区锚点、锁屏通知条数、卡片字面与字色。凹槽卡**只在锁屏**替换，拉下通知栏即还原原生卡；旋钮关掉时靠 `res/values/ids.xml` 里那几枚 tag id 把原字面、原字色、原字号、原 padding 还回去。<br>**岛**：`anzhi/island/` 下 9 个文件 —— 控制器、事件源、布局、状态、偏好、视图、歌词条、媒体监听。挂在 SystemUI 的应用浮层里，不在应用层 | 承重（锁屏与岛都是界面本体；键不存在时走默认值） |
| `hardware_google_pixel-sepolicy.patch` | `hardware/google/pixel-sepolicy` | 4 个 `.te` 里把 Google 自己**重复声明**的 SELinux type 注释掉（`wifi_logging_data_file` / `mm_logd_vendor_data_file` / `debugfs_page_owner` / `logger_app`），每处都留了 `[anzhi-build-fix]` 标记和「正主在哪个文件」 | **承重**（不套就编不过，`checkpolicy` 直接挂） |
| `device_google_bluejay.patch` | `device/google/bluejay` | 三处胶水（下面逐条） | 承重 |
| `external_okhttp_visibility_leftover.patch` | `external/okhttp` | `Android.bp` 里给 `//packages/apps/AnzhiOS` 开 visibility，共 3 行 | 不承重，是弃用方案的残留 —— 见下 |
| `untracked_list.txt` | — | 树内 `device/google/bluejay` 下所有未跟踪文件清单 | — |

### `device/google/bluejay` 那三处胶水

1. `lineage_bluejay.mk` 末尾加 `$(call inherit-product, device/anzhi/bluejay/device.mk)`
   —— 仓库里那份 `device/bluejay/device.mk` 就是靠这一行才进产品的，没有它整份 device.mk 是死文件。
2. `bluejay/BoardConfig.mk`：把 `include $(VENDOR_PATH)/BoardConfigVendor.mk` 改成
   `-include vendor/google/bluejay/BoardConfigVendor.mk`（缺 blob 时不再直接报错），
   再加 `include device/google/bluejay/BoardConfig_anzhi.mk`。
3. `aosp_bluejay.mk`：**只有版权头重排 + 末尾一行悬空注释**，没有功能改动。这条如实标出来，别当有效改动读。

### `external_okhttp_visibility_leftover.patch` 为什么不承重

`app/Android.bp` 的 `static_libs` 里要的是 `anzhi-okhttp`（`app/libs/Android.bp` 的 `java_import`，
吃仓库自带的 `okhttp-4.12.0.jar`）和 `okio-lib`，**没有 `okhttp`**。而 `okio-lib` 定义在
`external/okio/Android.bp`，上游自带的 visibility 就够用。

留着那 3 行只是因为回退要碰 `.bp` ⇒ 触发全树 soong 重跑。记在这里而不是偷偷删，是为了不让它
下次又被当成「必需的树侧改动」。

## 树内未跟踪文件与 overlay 的生效关系

`device/google/bluejay/overlay/frameworks/base/core/res/res/values/config.xml` 这份**没有定义**
`config_defaultAssistantAccessComponent`，和仓库那份 `device/bluejay/overlay/...` 只是路径像。

**仓库那份 overlay 才是生效路径**：`device/anzhi/bluejay/device.mk` 里
`DEVICE_PACKAGE_OVERLAYS += device/anzhi/bluejay/overlay` → soong 编成静态 RRO
`/vendor/overlay/framework-res__lineage_bluejay__auto_generated_rro_vendor.apk`
（`targetPackage=android`、`isStatic=true`），运行时**盖住** `frameworks_base` 那份补丁改的上游值。

⇒ 两份现在同值（都是只留安知一个组件），但**真正起作用的是 overlay**；改 overlay 要
`m vendorimage` + 刷 vendor 才进手机。

`device/google/bluejay/sepolicy/file_contexts` —— 对应仓库的 `device/bluejay/sepolicy/file_contexts`。

## 字体

锁屏那套像素字体需要把 Fusion Pixel Font 装进 `frameworks/base` 的数据目录，许可说明见
`third-party/OFL-1.1.txt`。字体由旋钮 `anzhi_ls_typeface` 控制（`0` = 系统字体，`1` = 像素字体）。

## 怎么应用

```bash
cd <lineageos 树根>
git -C frameworks/base                 apply <repo>/patches/frameworks_base__core_res_config_xml.patch
git -C frameworks/base                 apply <repo>/patches/frameworks_base__systemui_keyguard_indication_area.patch
git -C frameworks/base                 apply <repo>/patches/frameworks_base__systemui_lockscreen_knobs.patch
git -C hardware/google/pixel-sepolicy  apply <repo>/patches/hardware_google_pixel-sepolicy.patch
git -C device/google/bluejay           apply <repo>/patches/device_google_bluejay.patch
```

前提：`lineage-23.2` / AOSP BP4A。行号会随上游更新漂移，打不上时按资源名和上面「改了什么」
逐条手改，不要硬 fuzz。

`external_okhttp_visibility_leftover.patch` 不用打（见上面那节）。
