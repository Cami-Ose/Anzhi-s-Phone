# # Anzhi's Phone — 产品配置

# ── # 1. PRODUCT_PACKAGES ──

PRODUCT_PACKAGES += AnzhiOS

PRODUCT_PACKAGES += AnzhiCore

# ── # 2. PRODUCT_COPY_FILES ──

PRODUCT_COPY_FILES += \
    vendor/anzhi/privapp-permissions/privapp-permissions-com.anzhi.os.xml:$(TARGET_COPY_OUT_SYSTEM_EXT)/etc/permissions/privapp-permissions-com.anzhi.os.xml

PRODUCT_COPY_FILES += \
    frameworks/native/data/etc/android.software.notification_assistant.xml:$(TARGET_COPY_OUT_SYSTEM_EXT)/etc/permissions/android.software.notification_assistant.xml

PRODUCT_COPY_FILES += \
    device/anzhi/bluejay/anzhi-sysconfig.xml:$(TARGET_COPY_OUT_SYSTEM_EXT)/etc/sysconfig/anzhi-sysconfig.xml

# 运行时权限（dangerous 级）默认授予 —— 只对 dangerous 有效，sig|priv 走 privapp 白名单
PRODUCT_COPY_FILES += \
    vendor/anzhi/default-permissions/anzhi-runtime-grant.xml:$(TARGET_COPY_OUT_SYSTEM_EXT)/etc/default-permissions/anzhi-runtime-grant.xml

# ── # 3. 框架资源覆盖（通知助理开机默认启用） ──

DEVICE_PACKAGE_OVERLAYS += device/anzhi/bluejay/overlay

# ── # 4. 系统属性（属性名必须与 app 侧 SystemProperties.get 逐字一致） # persist.v… ──

PRODUCT_PRODUCT_PROPERTIES += \
    persist.dbg.volte_avail_ovr=1 \
    persist.dbg.vt_avail_ovr=1

