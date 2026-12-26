/**
 * 脚本用途：在 disposable emulator 上自动预置无障碍授权、允许操作的应用与桌面桥会话，
 * 把桥侧验证所需的手工点击固化为可复现步骤。
 *
 * 授权边界（AGENTS.md「人工授权边界」）：本脚本只允许在一次性模拟器与 debug 变体上运行。
 * 它拒绝在非 emulator- 前缀的 serial 上执行——真机的无障碍授权、安装确认与
 * 敏感权限必须由用户亲自完成，不得由脚本绕过或伪造。
 *
 * 三个阶段的必要性各不相同：
 * - accessibility：写 secure settings 后系统会真正 bind 服务（已实测），无需点系统设置；
 * - disclosure：App 自身要求的知情同意，未接受时所有无障碍方法都返回 PERMISSION_DENIED。
 *   当前界面没有单独的同意按钮：在「允许操作的应用」页打开某个应用的开关即视为已阅读披露；
 * - bridge：一次性码只显示在屏幕上且 2 分钟失效，读到后立即经 stdin 交给 aactl 配对，
 *   不写入参数、报告或磁盘。
 *
 * 界面文案一律从 android/app/src/main/res/values 读取，并由 provision-bridge.test.mjs
 * 锁定它们仍被对应界面引用——旧版把文案写死在脚本里，界面改版后悄悄失效了很久。
 */

import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const REPOSITORY_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const EXECUTABLE_SUFFIX = process.platform === "win32" ? ".exe" : "";

const APP_PACKAGE = "dev.aiauto.android";

/** 无障碍服务的完整组件名。 */
const ACCESSIBILITY_SERVICE =
  `${APP_PACKAGE}/dev.aiauto.android.accessibility.AiAutomationAccessibilityService`;

/** App 持久化授权范围的位置，与 AccessibilitySettingsRepository 保持一致（测试锁定）。 */
export const SETTINGS_STORE = {
  file: "accessibility-settings",
  disclosureKey: "disclosure-accepted",
  targetsKey: "target-packages",
};

/**
 * 脚本依赖的界面文案：资源名，以及必须仍在使用它的源文件。
 *
 * 底部标签是例外：AppTab 把文字写死在 Kotlin 里而不引用资源，
 * 所以用 literal 标记，由测试断言两处文字相同。
 */
export const UI_ANCHORS = {
  serviceLabel: { resource: "accessibility_service_label", usedBy: "AndroidManifest.xml" },
  settingsTab: { resource: "tab_settings", usedBy: "ui/components/AppComponents.kt", literal: true },
  appsEntry: { resource: "settings_accessibility_title", usedBy: "ui/settings/SettingsScreen.kt" },
  appsLoading: {
    resource: "accessibility_apps_loading",
    usedBy: "ui/accessibility/AccessibilityScreen.kt",
  },
  bridgeEntry: { resource: "settings_bridge_title", usedBy: "ui/settings/SettingsScreen.kt" },
  bridgeStart: { resource: "bridge_start", usedBy: "ui/bridge/DesktopBridgeScreen.kt" },
  bridgeStop: { resource: "bridge_stop", usedBy: "ui/bridge/DesktopBridgeScreen.kt" },
  codeLabel: {
    resource: "bridge_pair_sheet_code_label",
    usedBy: "ui/bridge/DesktopBridgeScreen.kt",
  },
  codeSheetCancel: { resource: "bridge_pair_cancel", usedBy: "ui/bridge/DesktopBridgeScreen.kt" },
};

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/** 可预期的阶段失败：带阶段名与现场可见文字，供报告使用。 */
class StageError extends Error {
  constructor(message, tree) {
    super(message);
    this.visibleLabels = tree ? visibleLabels(tree) : undefined;
  }
}

// ---------------------------------------------------------------------------
// 纯函数：资源、层级与设备状态的解析，全部可脱离设备测试。
// ---------------------------------------------------------------------------

const decodeXml = (value) =>
  value
    .replace(/&#(\d+);/g, (_, code) => String.fromCodePoint(Number(code)))
    .replace(/&#x([0-9a-f]+);/gi, (_, code) => String.fromCodePoint(parseInt(code, 16)))
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&amp;/g, "&");

/** 从 res/values 读取全部字符串资源；App 目前只有默认语言，不存在按语言挑选的问题。 */
export const readStringResources = (
  directory = path.join(REPOSITORY_ROOT, "android/app/src/main/res/values"),
) => {
  const strings = new Map();
  for (const file of fs.readdirSync(directory).filter((name) => name.endsWith(".xml"))) {
    const xml = fs.readFileSync(path.join(directory, file), "utf8");
    for (const [, name, value] of xml.matchAll(/<string name="([^"]+)"[^>]*>([\s\S]*?)<\/string>/g)) {
      strings.set(name, decodeXml(value));
    }
  }
  return strings;
};

/** 解析脚本要用的文案；资源被改名或删除时在触碰设备之前就报错。 */
export const resolveLabels = (strings = readStringResources()) =>
  Object.fromEntries(
    Object.entries(UI_ANCHORS).map(([anchor, { resource }]) => {
      const text = strings.get(resource);
      if (!text) throw new Error(`UI string ${resource} (${anchor}) no longer exists in res/values`);
      return [anchor, text];
    }),
  );

/** 把 uiautomator 层级解析成带父子关系的节点树；层级为空或残缺时抛错。 */
export const parseHierarchy = (xml) => {
  const root = { attributes: {}, children: [], parent: null };
  let current = root;
  for (const [tag, attributes, selfClosing] of xml.matchAll(
    /<node\b((?:\s+[\w-]+="[^"]*")*)\s*(\/?)>|<\/node>/g,
  )) {
    if (tag === "</node>") {
      current = current.parent ?? root;
      continue;
    }
    const node = { attributes: {}, children: [], parent: current };
    for (const [, name, value] of attributes.matchAll(/([\w-]+)="([^"]*)"/g)) {
      node.attributes[name] = decodeXml(value);
    }
    const bounds = /^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$/.exec(node.attributes.bounds ?? "");
    if (bounds) {
      const [left, top, right, bottom] = bounds.slice(1).map(Number);
      node.bounds = { left, top, right, bottom };
    }
    current.children.push(node);
    if (!selfClosing) current = node;
  }
  if (root.children.length === 0) throw new Error("UI hierarchy is empty or malformed");
  return root;
};

const descendants = (node) => node.children.flatMap((child) => [child, ...descendants(child)]);

const appNodes = (tree) =>
  descendants(tree).filter((node) => node.attributes.package === APP_PACKAGE && node.bounds);

const isClickable = (node) => node.attributes.clickable === "true";

const hasText = (tree, text) => appNodes(tree).some((node) => node.attributes.text === text);

const center = ({ bounds }) => ({
  x: Math.trunc((bounds.left + bounds.right) / 2),
  y: Math.trunc((bounds.top + bounds.bottom) / 2),
});

/**
 * 中心点是否落在所属滚动容器的可视区内。
 * Compose 会报告滚出可视区一部分的行，直接点它的中心会点到状态栏或底栏上。
 */
const isTappable = (node) => {
  const { x, y } = center(node);
  for (let ancestor = node.parent; ancestor; ancestor = ancestor.parent) {
    if (ancestor.attributes.scrollable !== "true" || !ancestor.bounds) continue;
    const { left, top, right, bottom } = ancestor.bounds;
    if (x <= left || x >= right || y <= top + 4 || y >= bottom - 4) return false;
  }
  return true;
};

/**
 * 查找文字完全等于 label 的可点击控件：从文字节点向上找最近的可点击容器。
 *
 * 必须要求可点击：「我的」同时是页面标题，「允许操作的应用」同时出现在顶部摘要卡里，
 * 按文字取第一个匹配会点到这些不响应的副本。命中多个时拒绝猜测。
 */
export const findClickable = (tree, label) => {
  const matches = new Set();
  for (const text of appNodes(tree).filter((node) => node.attributes.text === label)) {
    let node = text;
    while (node && !isClickable(node)) node = node.parent;
    if (node?.bounds && isTappable(node)) matches.add(node);
  }
  if (matches.size > 1) {
    throw new StageError(`label "${label}" matches ${matches.size} clickable controls`, tree);
  }
  return [...matches][0];
};

/**
 * 查找某个包名所在行的授权开关。
 *
 * 自绘开关在层级里既没有文字也没有 checked 状态，只能靠「与包名同一父节点、
 * 位于其右侧且纵向重叠」来识别；行被截断、开关尚未出现时返回 undefined 以便继续滚动。
 */
export const findAppSwitch = (tree, packageName) => {
  const label = appNodes(tree).find((node) => node.attributes.text === packageName);
  if (!label) return undefined;
  return label.parent.children.find(
    (node) =>
      isClickable(node) &&
      node.bounds &&
      node.bounds.left >= label.bounds.right &&
      node.bounds.top < label.bounds.bottom &&
      node.bounds.bottom > label.bounds.top &&
      isTappable(node),
  );
};

/** 读取弹窗里的一次性码：只认「一次性配对码」标签同一张卡片内的六位数字。 */
export const findPairingCode = (tree, codeLabel) => {
  const label = appNodes(tree).find((node) => node.attributes.text === codeLabel);
  return label?.parent.children
    .map((node) => node.attributes.text ?? "")
    .find((text) => /^\d{6}$/.test(text));
};

/** 遮掉任何六位数字：失败现场的可见文字与 aactl 报错都会进报告。 */
export const redactCodes = (text) => text.replace(/\d{6}/g, "<redacted>");

const visibleLabels = (tree) =>
  descendants(tree)
    .map((node) => node.attributes.text || node.attributes["content-desc"] || "")
    .filter(Boolean)
    .map((label) => redactCodes(label).slice(0, 24));

/**
 * 从 dumpsys accessibility 判断本服务的真实状态。
 *
 * 判据取 Bound services 而非 settings 的值：settings 只是一个字符串，写入成功不等于
 * 服务已 bind。Bound 段落只给出服务名称而没有组件名，因此按 label 匹配。
 */
export const parseServiceState = (dump, serviceLabel) => {
  const bound = /Bound services:\{([\s\S]*?)\}\s*\n\s*Enabled services:/.exec(dump)?.[1] ?? "";
  const crashed = /Crashed services:\{(.*)\}/.exec(dump)?.[1] ?? "";
  return {
    bound: bound.includes(`label=${serviceLabel},`),
    crashed: crashed.includes(ACCESSIBILITY_SERVICE),
  };
};

/** 解析 App 已保存的授权范围；文件不存在（从未保存过）等价于未授权。 */
export const parseStoredSettings = (xml) => {
  const targets = new RegExp(
    `<set name="${SETTINGS_STORE.targetsKey}">([\\s\\S]*?)</set>`,
  ).exec(xml)?.[1] ?? "";
  return {
    disclosureAccepted: new RegExp(
      `<boolean name="${SETTINGS_STORE.disclosureKey}" value="true"`,
    ).test(xml),
    targetPackages: [...targets.matchAll(/<string>([^<]*)<\/string>/g)]
      .map((match) => decodeXml(match[1]))
      .sort(),
  };
};

/** 拒绝在真机上运行：真机授权必须由用户完成。 */
export const requireDisposableEmulator = (serial) => {
  if (!serial.startsWith("emulator-")) {
    throw new Error(
      `Refusing to provision ${serial}: only disposable emulators may be provisioned ` +
        "automatically. Real devices require the user to grant accessibility, " +
        "installation and sensitive permissions in person.",
    );
  }
};

// ---------------------------------------------------------------------------
// 设备访问
// ---------------------------------------------------------------------------

/** 与 aactl 使用同一个 adb：版本不同的两个 adb 会互相重启 server，让设备短暂离线。 */
const resolveAdb = (explicit) => {
  if (explicit) return explicit;
  if (process.env.AACTL_ADB_PATH) return process.env.AACTL_ADB_PATH;
  const sdk = process.env.ANDROID_HOME ?? process.env.ANDROID_SDK_ROOT;
  const bundled = sdk && path.join(sdk, "platform-tools", `adb${EXECUTABLE_SUFFIX}`);
  return bundled && fs.existsSync(bundled) ? bundled : "adb";
};

/** 绑定到单一 serial 的设备句柄；所有命令都显式带 -s。 */
class Device {
  constructor(serial, adbPath) {
    this.serial = serial;
    this.adbPath = adbPath;
  }

  adb(args, { allowFailure = false } = {}) {
    const result = spawnSync(this.adbPath, ["-s", this.serial, ...args], {
      encoding: "utf8",
      timeout: 60_000,
      maxBuffer: 64 * 1024 * 1024,
      windowsHide: true,
    });
    if (result.error) throw new Error(`adb failed to run: ${result.error.message}`);
    if (result.status !== 0 && !allowFailure) {
      throw new Error(`adb ${args.join(" ")} failed: ${(result.stderr || result.stdout).trim()}`);
    }
    return { ok: result.status === 0, stdout: (result.stdout ?? "").trim() };
  }

  shell(command, options) {
    return this.adb(["shell", command], options);
  }

  /**
   * 读取当前界面层级。
   *
   * dump 前先删旧文件：dump 失败时读到上一次的层级会让脚本按过期坐标点击。
   * 读完立即删除：配对弹窗的层级里含一次性码，不能留在设备上。
   * 页面切换期间 uiautomator 可能等不到 idle 而不产出文件，此时返回 undefined 供调用方重试；
   * adb 本身失败（例如设备离线）仍会抛错，不与「界面没准备好」混淆。
   */
  hierarchy() {
    const file = "/data/local/tmp/provision-bridge.xml";
    const { stdout } = this.adb([
      "exec-out",
      `rm -f ${file}; uiautomator dump ${file} >/dev/null 2>&1; cat ${file} 2>/dev/null; rm -f ${file}`,
    ]);
    return stdout ? parseHierarchy(stdout) : undefined;
  }

  tap(node) {
    const { x, y } = center(node);
    this.shell(`input tap ${x} ${y}`);
  }

  /** 反复读取层级直到 find 命中；超时抛错并附上现场可见文字。 */
  async waitFor(description, find, attempts = 6) {
    let tree;
    for (let attempt = 0; attempt < attempts; attempt += 1) {
      if (attempt > 0) await sleep(500);
      const latest = this.hierarchy();
      if (!latest) continue;
      tree = latest;
      const found = find(tree);
      if (found) return found;
    }
    throw new StageError(`${description} not found`, tree);
  }

  /** 在当前页的滚动容器里向下翻一屏的四成多，保证相邻两屏有重叠、不会跳过某一行。 */
  scrollDown(tree) {
    const container = appNodes(tree).find((node) => node.attributes.scrollable === "true");
    if (!container) return;
    const { left, top, right, bottom } = container.bounds;
    const x = Math.trunc((left + right) / 2);
    const at = (ratio) => Math.trunc(top + (bottom - top) * ratio);
    this.shell(`input swipe ${x} ${at(0.8)} ${x} ${at(0.35)} 500`);
  }

  /**
   * 向下滚动查找，连续两次内容相同即到底。
   * isLoading 为真时只等待：内容还没出来的页面很短，会被误判为已经到底。
   */
  async scrollTo(description, find, isLoading = () => false) {
    let previous = "";
    let tree;
    for (let page = 0; page < 40; page += 1) {
      tree = await this.waitFor("app window", (candidate) => appNodes(candidate).length > 0 && candidate);
      const found = find(tree);
      if (found) return found;
      if (!isLoading(tree)) {
        const signature = pageSignature(tree);
        if (signature === previous) break;
        previous = signature;
        this.scrollDown(tree);
      }
      await sleep(400);
    }
    throw new StageError(`${description} not found`, tree);
  }

  /**
   * 读取 App 已保存的授权范围。run-as 只对可调试包有效，天然限定在 debug 变体。
   *
   * 只有「文件不存在」算作从未授权；其他读取失败必须抛错——误当成未授权会把
   * 已经打开的开关点成关闭。
   */
  storedSettings() {
    const file = `shared_prefs/${SETTINGS_STORE.file}.xml`;
    const { stdout } = this.shell(
      `run-as ${APP_PACKAGE} sh -c 'test ! -f ${file} || cat ${file}'`,
    );
    return parseStoredSettings(stdout);
  }

  serviceState(serviceLabel) {
    return parseServiceState(this.shell("dumpsys accessibility").stdout, serviceLabel);
  }

  /** 等待服务绑定；绑定是异步的，写完 settings 立刻读会得到空的 Bound services。 */
  async waitForService(serviceLabel) {
    let state;
    for (let attempt = 0; attempt < 16; attempt += 1) {
      if (attempt > 0) await sleep(1000);
      state = this.serviceState(serviceLabel);
      if (state.bound && !state.crashed) return state;
    }
    throw new StageError(`accessibility service is not running: ${JSON.stringify(state)}`);
  }
}

/** 用文字与位置概括一屏内容，判断滚动是否还有进展。 */
const pageSignature = (tree) =>
  appNodes(tree)
    .map((node) => `${node.attributes.text}@${node.attributes.bounds}`)
    .join("|");

// ---------------------------------------------------------------------------
// 预置阶段
// ---------------------------------------------------------------------------

/**
 * 启用无障碍服务并确认系统真的完成绑定。
 *
 * 已绑定时不重写，避免无谓地重启服务。未绑定时先删后写：force-stop 会让系统停掉服务，
 * 部分版本把它标为 crashed 而保留旧值，此时写入相同的值不会触发重新绑定。
 */
const provisionAccessibility = async (device, labels) => {
  const { bound, crashed } = device.serviceState(labels.serviceLabel);
  if (!bound || crashed) {
    device.shell("settings delete secure enabled_accessibility_services");
    device.shell(`settings put secure enabled_accessibility_services ${ACCESSIBILITY_SERVICE}`);
    device.shell("settings put secure accessibility_enabled 1");
  }
  return device.waitForService(labels.serviceLabel);
};

/**
 * 从干净的首页进入「我的」标签页里的某个入口。
 *
 * 用 CLEAR_TASK 重建界面而不是 force-stop 或连按返回键：force-stop 会让系统关掉刚启用的
 * 无障碍服务，返回键在顶层会直接退出 App（旧版脚本就是这样退回桌面的）。
 */
const openSettingsEntry = async (device, labels, entryLabel) => {
  device.shell(`am start -W -f 0x10008000 -n ${APP_PACKAGE}/.MainActivity`);
  device.tap(await device.waitFor("settings tab", (tree) => findClickable(tree, labels.settingsTab)));
  device.tap(
    await device.scrollTo(`settings entry "${entryLabel}"`, (tree) => findClickable(tree, entryLabel)),
  );
};

/**
 * 在「允许操作的应用」页打开目标应用的开关，同时完成 App 的披露同意。
 *
 * 只补齐缺少的应用、从不关闭已有的：开关是反转式的，而层级不报告它的选中状态，
 * 所以每次点击前后都以 App 已保存的配置为准。点击未生效时停止，不盲目重试。
 */
const provisionDisclosure = async (device, labels, targetPackages) => {
  const missing = () => {
    const stored = device.storedSettings();
    return targetPackages.filter((name) => !stored.targetPackages.includes(name));
  };
  let pending = missing();
  if (pending.length > 0) {
    await openSettingsEntry(device, labels, labels.appsEntry);
    await device.waitFor("allowed apps page", (tree) => !findClickable(tree, labels.appsEntry));
  }
  while (pending.length > 0) {
    // 一次向下滚动内处理所有目标，顺序由界面决定，调用方不必按列表顺序传参。
    const hit = await device.scrollTo(
      `switch for ${pending.join(", ")} (not installed or no launcher entry)`,
      (tree) => {
        const name = pending.find((candidate) => findAppSwitch(tree, candidate));
        return name && { name, node: findAppSwitch(tree, name) };
      },
      (tree) => hasText(tree, labels.appsLoading),
    );
    device.tap(hit.node);
    for (let attempt = 0; attempt < 6 && pending.includes(hit.name); attempt += 1) {
      await sleep(300);
      pending = missing();
    }
    if (pending.includes(hit.name)) {
      throw new StageError(`tapping the switch did not allow ${hit.name}`);
    }
  }
  const stored = device.storedSettings();
  if (!stored.disclosureAccepted) throw new StageError("the App did not record disclosure consent");
  return { allowedPackages: stored.targetPackages };
};

/** 用 aactl 完成配对。码只经 stdin 传递，不进入进程参数、shell 历史或脚本输出。 */
const pairDesktop = (device, aactlPath, code) => {
  const result = spawnSync(
    aactlPath,
    ["bridge", "open", "--device", device.serial, "--json"],
    {
      input: `${code}\n`,
      encoding: "utf8",
      timeout: 60_000,
      windowsHide: true,
      // 没有明确路径时保留 aactl 自己的查找规则，不把裸命令名当作路径传给它。
      env: path.isAbsolute(device.adbPath)
        ? { ...process.env, AACTL_ADB_PATH: device.adbPath }
        : process.env,
    },
  );
  if (result.error) throw new StageError(`aactl failed to run: ${result.error.message}`);
  let envelope;
  try {
    envelope = JSON.parse(result.stdout);
  } catch {
    throw new StageError(`aactl bridge open returned no JSON (exit ${result.status})`);
  }
  if (!envelope.ok) {
    throw new StageError(redactCodes(`${envelope.error?.code}: ${envelope.error?.message}`));
  }
  return { paired: true, expiresAt: envelope.data.expiresAt };
};

/**
 * 重新开启桌面桥，读取新的一次性码并立即配对。
 *
 * 总是先关再开：上次留下的码可能只剩几秒有效期，已连接状态则根本不显示码。
 */
const provisionBridge = async (device, labels, aactlPath) => {
  await openSettingsEntry(device, labels, labels.bridgeEntry);

  const findControl = (tree) => {
    // 码弹窗盖住整页，必须先关掉它才能看到开关按钮。
    if (findPairingCode(tree, labels.codeLabel)) {
      const node = findClickable(tree, labels.codeSheetCancel);
      return node && { kind: "sheet", node };
    }
    const start = findClickable(tree, labels.bridgeStart);
    if (start) return { kind: "start", node: start };
    const stop = findClickable(tree, labels.bridgeStop);
    return stop && { kind: "stop", node: stop };
  };

  let control = await device.waitFor("desktop bridge page", (tree) =>
    findControl(tree) || (!findClickable(tree, labels.bridgeEntry) && { kind: "scroll" }));
  // 最多三步：关弹窗、关桥、开桥；每一步都重新读界面确认上一步已生效。
  for (const kind of ["sheet", "stop"]) {
    if (control.kind === "scroll") {
      control = await device.scrollTo("desktop bridge switch", findControl);
    }
    if (control.kind !== kind) continue;
    device.tap(control.node);
    control = await device.waitFor("desktop bridge switch", (tree) => {
      const next = findControl(tree);
      return next?.kind !== kind && next;
    });
  }
  if (control.kind !== "start") throw new StageError(`unexpected bridge state ${control.kind}`);
  device.tap(control.node);

  const code = await device.waitFor("pairing code", (tree) => findPairingCode(tree, labels.codeLabel));
  return pairDesktop(device, aactlPath, code);
};

// ---------------------------------------------------------------------------
// 命令入口
// ---------------------------------------------------------------------------

const USAGE =
  "Usage: node scripts/emulator/provision-bridge.mjs provision|accessibility " +
  "--device emulator-5554 [--target-packages a,b] [--aactl PATH] [--adb PATH]";

export const parseArguments = (argv) => {
  const options = { command: "", device: "", "target-packages": "com.android.settings", aactl: "", adb: "" };
  for (let index = 0; index < argv.length; index += 1) {
    const token = argv[index];
    if (!token.startsWith("--")) {
      if (options.command) throw new Error(USAGE);
      options.command = token;
      continue;
    }
    const [name, inline] = token.slice(2).split("=");
    if (name === "command" || !(name in options)) throw new Error(USAGE);
    options[name] = inline ?? argv[++index] ?? "";
  }
  const targetPackages = options["target-packages"]
    .split(",")
    .map((name) => name.trim())
    .filter(Boolean);
  if (!options.device || !["provision", "accessibility"].includes(options.command)) {
    throw new Error(USAGE);
  }
  if (targetPackages.length === 0) throw new Error("--target-packages must name at least one package");
  // App 的应用列表不含自身，提前说明比滚完整个列表再报「找不到开关」有用。
  if (targetPackages.includes(APP_PACKAGE)) {
    throw new Error(`${APP_PACKAGE} cannot be a target: the App excludes itself from its app list`);
  }
  return { ...options, targetPackages };
};

const main = async () => {
  let options;
  try {
    options = parseArguments(process.argv.slice(2));
    requireDisposableEmulator(options.device);
  } catch (error) {
    console.error(error.message);
    process.exitCode = 2;
    return;
  }

  const labels = resolveLabels();
  const aactlPath =
    options.aactl || path.join(REPOSITORY_ROOT, "bin", `aactl${EXECUTABLE_SUFFIX}`);
  if (options.command === "provision" && !fs.existsSync(aactlPath)) {
    throw new Error(`aactl not found at ${aactlPath}. Run "make build" or pass --aactl.`);
  }

  const device = new Device(options.device, resolveAdb(options.adb));
  if (device.adb(["get-state"]).stdout !== "device") {
    throw new Error(`${options.device} is not online`);
  }
  // run-as 只对可调试包成功：顺带确认 App 已安装，且不是 release 变体。
  if (!device.shell(`run-as ${APP_PACKAGE} id`, { allowFailure: true }).ok) {
    throw new Error(`${APP_PACKAGE} must be installed as a debug build before provisioning`);
  }

  const stages = [["accessibility", () => provisionAccessibility(device, labels)]];
  if (options.command === "provision") {
    stages.push(
      ["disclosure", () => provisionDisclosure(device, labels, options.targetPackages)],
      ["bridge", () => provisionBridge(device, labels, aactlPath)],
      // uiautomator 每次读取都会暂时挂起其他无障碍服务，结束前必须确认它已恢复绑定，
      // 否则调用方紧接着的第一次桥调用会失败。
      ["accessibility-restored", () => device.waitForService(labels.serviceLabel)],
    );
  }

  const report = { device: options.device, stages: [], ok: true };
  for (const [stage, run] of stages) {
    try {
      report.stages.push({ stage, ok: true, ...(await run()) });
    } catch (error) {
      report.stages.push({
        stage,
        ok: false,
        reason: redactCodes(error.message),
        visibleLabels: error.visibleLabels,
      });
      report.ok = false;
      process.exitCode = 1;
      break;
    }
  }
  console.log(JSON.stringify(report, null, 2));
};

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((error) => {
    console.error(error.message);
    process.exitCode = 1;
  });
}
