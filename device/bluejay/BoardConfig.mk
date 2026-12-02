# # Anzhi's Phone — BoardConfig.mk 覆盖配置

# ── # Kernel 预编译模块路径（避免每次从 GitHub 同步） # device/google/bluejay-ker… ──

TARGET_KERNEL_DIR := device/google/bluejay-kernels/6.1
KERNEL_MODULE_DIR := $(TARGET_KERNEL_DIR)
BOARD_VENDOR_KERNEL_MODULES := $(wildcard $(KERNEL_MODULE_DIR)/*.ko)
BOARD_VENDOR_KERNEL_MODULES_LOAD := $(strip $(shell cat $(KERNEL_MODULE_DIR)/vendor_dlkm.modules.load))

# ── # SELinux：Enforcing 模式（Step 14 收紧） # # 开发阶段：取消注释 androidboot.… ──

# ── # SELinux 策略目录 # 把 anzhi_service.te 所在目录加入编译路径 ──

BOARD_SEPOLICY_DIRS += vendor/anzhi/sepolicy

# ── # 编译线程数（适配本机内存） # Pixel 6a 源码编译建议 -j4 避免 OOM（本机 7.6GB RAM） # … ──

