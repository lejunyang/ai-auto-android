# 模块用途：统一封装本地与 CI 的协议、Skills、Go、Android 构建和发布入口。
SHELL := /bin/sh
GO ?= go
VERSION ?= dev
DIST_DIR ?= dist
BUNDLES ?= full,slim
ANDROID_GRADLEW ?= ./android/gradlew
ANDROID_GRADLE_FLAGS ?= --no-daemon

# osdk 工具链入口。Android 构建必须经 osdk exec 才能拿到 JAVA_HOME 与
# ANDROID_HOME / ANDROID_SDK_ROOT / ANDROID_AVD_HOME —— osdk.toml 的 pin 只决定
# 「装哪个版本」，不会把这些变量写进当前 shell，直接调 gradlew 会报
# 「SDK location not found」。
OSDK ?= osdk

# 版本一律不在此处重写，只列工具 id，由 osdk 解析 osdk.toml 的 pin。
#
# 这里曾经必须写成 `-t java@21.0.12.1+1` 等完整坐标：`osdk exec -t <tool>`（不带
# @版本）会忽略项目 pin 并按 latest 解析，于是注入 JDK 26 的 JAVA_HOME，Gradle 报
# 「Cannot find a Java installation … languageVersion=21」。该缺陷已在 one-sdk
# 侧修复（bare operand 现在继承项目 pin），故此处回到只列 id 的写法——单一事实
# 来源仍是 osdk.toml，改 pin 不需要同步改 Makefile。
OSDK_ANDROID_TOOLS ?= -t java -t android-platforms -t android-build-tools -t android-platform-tools
OSDK_EXEC_ANDROID ?= $(OSDK) exec $(OSDK_ANDROID_TOOLS) --

# Gradle wrapper 的启动脚本按平台分两份。POSIX 的 `gradlew` 是 shell 脚本，
# Windows 上 osdk exec 直接 CreateProcess 它会得到 os error 193（不是有效的
# Win32 程序），必须换成 `gradlew.bat`。判定用 make 自带的 OS 变量：即使在
# msys make 里，Windows 下它也恒为 Windows_NT（MSYSTEM 在 conda 的 m2 包下为空，
# 不能用）。
ifeq ($(OS),Windows_NT)
ANDROID_GRADLEW_LAUNCHER ?= $(ANDROID_GRADLEW).bat
else
ANDROID_GRADLEW_LAUNCHER ?= $(ANDROID_GRADLEW)
endif


.PHONY: verify doctor fake-adb-smoke protocol-smoke protocol-test skills-sync skills-smoke skills-check comments
.PHONY: go-fmt go-test go-vet go-cross-vet test build android-test android-lint android-build android-verify android-release-check android-release-scan release release-test

verify: fake-adb-smoke protocol-smoke skills-smoke comments
	@./scripts/verify-toolchains.sh --metadata-only

doctor:
	@./scripts/verify-toolchains.sh

fake-adb-smoke:
	@$(GO) test ./internal/adb -run '^(TestDeviceInfoReadsPropertiesForExplicitOnlineDevice|TestDevicesMapsTimeout|TestConnectRejectsInjectionBeforeStartingADB|TestTapWithMultipleDevicesTargetsExplicitSerial)$$'

protocol-smoke:
	@cd protocol && node scripts/validate.mjs

protocol-test: protocol-smoke

skills-sync:
	@node scripts/skills.mjs sync

skills-smoke:
	@node scripts/skills.mjs check
	@$(GO) test ./internal/cli -run '^TestSkillAactlCommandExamplesMatchCurrentCLI$$'

skills-check: skills-smoke

comments:
	@node scripts/check-comment-coverage.mjs
	@node scripts/check-comment-coverage.mjs --self-test

go-fmt:
	@sh ./scripts/check-go-format.sh

go-test:
	@$(GO) test ./...

go-vet:
	@$(GO) vet ./...

# 验证用途：在本机编译三个系统的生产与测试源码，发现误用平台文件后缀导致的缺失符号。
go-cross-vet:
	@node scripts/check-go-platforms.mjs "$(GO)"

test: protocol-test skills-check go-fmt go-test go-vet go-cross-vet

# 发布测试仅使用本地伪归档和注入下载器；也随 go-test 纳入全量验证。
release-test:
	@$(GO) test ./scripts/releasebundles -count=1

# 产物名按平台带扩展名。Windows 下若把 -o 指向已存在的同名无扩展名文件，go build 会以
# 「build output already exists and is not an object file」失败，使该目标首次成功、
# 第二次必失败；区分 aactl / aactl.exe 是让 build 可重复执行的前提。
ifeq ($(OS),Windows_NT)
AACTL_BIN ?= bin/aactl.exe
else
AACTL_BIN ?= bin/aactl
endif

# 构建前先删本目标自己的旧产物：go build 不覆盖非 object 文件，残留二进制会直接让
# 构建失败。只删这一个文件而不清空 bin/，避免动到使用者放在同目录的其他可执行文件。
build:
	@mkdir -p bin
	@rm -f "$(AACTL_BIN)"
	@$(GO) build -trimpath -ldflags "-s -w -X github.com/lejunyang/ai-auto-android/internal/cli.Version=$(VERSION)" -o "$(AACTL_BIN)" ./cmd/aactl

android-test:
	@$(OSDK_EXEC_ANDROID) "$(ANDROID_GRADLEW_LAUNCHER)" -p android $(ANDROID_GRADLE_FLAGS) testDebugUnitTest

android-lint:
	@$(OSDK_EXEC_ANDROID) "$(ANDROID_GRADLEW_LAUNCHER)" -p android $(ANDROID_GRADLE_FLAGS) lintDebug

android-build:
	@$(OSDK_EXEC_ANDROID) "$(ANDROID_GRADLEW_LAUNCHER)" -p android $(ANDROID_GRADLE_FLAGS) assembleDebug

# 一次 Gradle 调用串起三个任务，复用同一次配置阶段，比分别调用快得多。
android-verify:
	@$(OSDK_EXEC_ANDROID) "$(ANDROID_GRADLEW_LAUNCHER)" -p android $(ANDROID_GRADLE_FLAGS) \
		testDebugUnitTest assembleDebug lintDebug

# R8 release 包检查：未配置发布签名时产出 app-release-unsigned.apk，只用于暴露缺失的保留规则、
# 扫描零测试入口并对比体积；正式签名包由 make release 在签名环境变量齐全时产出。
ANDROID_RELEASE_APK ?= $(CURDIR)/android/app/build/outputs/apk/release/app-release-unsigned.apk

android-release-check:
	@$(OSDK_EXEC_ANDROID) "$(ANDROID_GRADLEW_LAUNCHER)" -p android $(ANDROID_GRADLE_FLAGS) :app:assembleRelease
	@$(MAKE) --no-print-directory android-release-scan ANDROID_RELEASE_APK="$(ANDROID_RELEASE_APK)"
	@ls -l android/app/build/outputs/apk/debug/app-debug.apk "$(ANDROID_RELEASE_APK)" 2>/dev/null || ls -l "$(ANDROID_RELEASE_APK)"

# 扫描指定 release APK 不含测试控制入口；ANDROID_RELEASE_APK 必须是绝对路径。
android-release-scan:
	@$(OSDK_EXEC_ANDROID) "$(ANDROID_GRADLEW_LAUNCHER)" -p android $(ANDROID_GRADLE_FLAGS) --no-configuration-cache \
		:test-control-core:verifyReleaseApk "-PreleaseApk=$(ANDROID_RELEASE_APK)"

release: verify
	@VERSION="$(VERSION)" DIST_DIR="$(DIST_DIR)" BUNDLES="$(BUNDLES)" GO="$(GO)" ANDROID_GRADLEW="$(ANDROID_GRADLEW_LAUNCHER)" \
		./scripts/release.sh

# 测试用途：独立验证虚拟显示验收脚本的设备守卫、主屏归属和黑帧判据，不启动设备。
.PHONY: emulator-vdisplay-test
emulator-vdisplay-test:
	@node --test scripts/emulator/virtual-display.test.mjs
