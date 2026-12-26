/**
 * 脚本用途：锁定桥预置脚本依赖的界面文案、存储键与层级形态，
 * 防止 App 界面改版后脚本悄悄失效；全部离线运行，不访问设备。
 */
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import {
  SETTINGS_STORE,
  UI_ANCHORS,
  findAppSwitch,
  findClickable,
  findPairingCode,
  parseArguments,
  parseHierarchy,
  parseServiceState,
  parseStoredSettings,
  readStringResources,
  redactCodes,
  requireDisposableEmulator,
  resolveLabels,
} from "./provision-bridge.mjs";

const mainSource = path.resolve(
  path.dirname(fileURLToPath(import.meta.url)), "../../android/app/src/main",
);
const readSource = (file) => {
  const kotlin = path.join(mainSource, "java/dev/aiauto/android", file);
  return fs.readFileSync(file.endsWith(".kt") ? kotlin : path.join(mainSource, file), "utf8");
};

const labels = resolveLabels();

/** 按 uiautomator 的真实格式拼节点；属性只保留脚本会读取的部分。 */
const node = (bounds, attributes = {}, children = []) => {
  const all = {
    text: "", package: "dev.aiauto.android", "content-desc": "",
    clickable: "false", scrollable: "false", bounds, ...attributes,
  };
  const rendered = Object.entries(all).map(([name, value]) => `${name}="${value}"`).join(" ");
  return children.length ? `<node ${rendered}>${children.join("")}</node>` : `<node ${rendered} />`;
};
const screen = (...children) =>
  parseHierarchy(`<?xml version='1.0'?><hierarchy rotation="0">${node("[0,0][320,640]", {}, children)}</hierarchy>`);

test("every UI label the script looks for is still used by the screen it targets", () => {
  for (const [anchor, { resource, usedBy, literal }] of Object.entries(UI_ANCHORS)) {
    const source = readSource(usedBy);
    if (literal) {
      // AppTab 把标签写死在 Kotlin 里：两处文字必须一致，否则脚本读资源会找错底部标签。
      assert.match(source, new RegExp(`SETTINGS\\("settings", "${labels[anchor]}"`), anchor);
    } else {
      assert.match(source, new RegExp(`(?:R\\.string\\.|@string/)${resource}\\b`), `${anchor} left ${usedBy}`);
    }
    // 占位符或换行会让「文字完全相等」的匹配永远不成立。
    assert.doesNotMatch(labels[anchor], /%\d?\$?[sd]|\\n/, anchor);
  }
});

test("a renamed string resource fails before the device is touched", () => {
  const strings = readStringResources();
  strings.delete(UI_ANCHORS.bridgeStart.resource);
  assert.throws(() => resolveLabels(strings), /bridge_start/);
});

test("stored settings keys match the App repository", () => {
  const source = readSource("accessibility/settings/AccessibilitySettingsRepository.kt");
  for (const [name, value] of [
    ["PREFERENCES_NAME", SETTINGS_STORE.file],
    ["KEY_DISCLOSURE_ACCEPTED", SETTINGS_STORE.disclosureKey],
    ["KEY_TARGET_PACKAGES", SETTINGS_STORE.targetsKey],
  ]) assert.ok(source.includes(`${name} = "${value}"`), name);
});

test("toggling an app is still what records disclosure consent", () => {
  const source = readSource("ui/accessibility/AccessibilityScreen.kt");
  const toggle = /fun togglePackage[\s\S]*?repository\.save\(settings\)/.exec(source)?.[0] ?? "";
  assert.match(toggle, /disclosureAccepted = true/);
});

test("the settings entry skips the same text in the summary card and page title", () => {
  const tree = screen(
    node("[0,24][320,548]", { scrollable: "true" }, [
      node("[20,41][57,67]", { text: labels.settingsTab }),
      node("[20,160][300,288]", {}, [node("[37,247][125,271]", { text: labels.appsEntry })]),
      node("[36,394][284,484]", { clickable: "true" }, [
        node("[36,429][56,449]", { "content-desc": labels.appsEntry }),
        node("[68,405][170,429]", { text: labels.appsEntry }),
      ]),
    ]),
    node("[236,555][312,603]", { clickable: "true" }, [
      node("[261,585][287,603]", { text: labels.settingsTab }),
    ]),
  );
  assert.equal(findClickable(tree, labels.appsEntry).bounds.top, 394);
  assert.equal(findClickable(tree, labels.settingsTab).bounds.top, 555);
  assert.equal(findClickable(tree, "不存在的文字"), undefined);
});

test("controls scrolled out of the viewport or owned by another app are not tappable", () => {
  const entry = (bounds, attributes = {}) =>
    node(bounds, { clickable: "true", ...attributes }, [node(bounds, { text: labels.appsEntry, ...attributes })]);
  const scrolled = (bounds) =>
    screen(node("[0,24][320,548]", { scrollable: "true" }, [entry(bounds)]));
  assert.equal(findClickable(scrolled("[36,0][284,24]"), labels.appsEntry), undefined);
  assert.equal(findClickable(scrolled("[36,530][284,600]"), labels.appsEntry), undefined);
  assert.ok(findClickable(scrolled("[36,400][284,464]"), labels.appsEntry));
  assert.equal(
    findClickable(screen(entry("[36,400][284,464]", { package: "com.example.other" })), labels.appsEntry),
    undefined,
  );
});

test("two equally labelled controls are refused instead of guessed", () => {
  const button = (bounds) => node(bounds, { clickable: "true", text: labels.bridgeStart });
  assert.throws(
    () => findClickable(screen(button("[0,100][320,150]"), button("[0,200][320,250]")), labels.bridgeStart),
    /matches 2/,
  );
});

/** 应用列表的一行：名称、包名与开关是同一卡片下的平级节点，没有行容器。 */
const appRow = (top, label, packageName, withSwitch = true) => [
  node(`[84,${top}][183,${top + 24}]`, { text: label }),
  node(`[84,${top + 24}][203,${top + 48}]`, { text: packageName }),
  ...(withSwitch ? [node(`[236,${top}][284,${top + 48}]`, { clickable: "true" })] : []),
];
const appList = (...rows) =>
  screen(node("[0,84][320,592]", { scrollable: "true" }, [node("[36,129][284,592]", {}, rows.flat())]));

test("an app switch is matched to its own row", () => {
  const tree = appList(
    appRow(232, "Camera", "com.android.camera2"),
    appRow(301, "Device Fixture", "dev.aiauto.fixture"),
    appRow(370, "Fixture Web", "dev.aiauto.fixture.web"),
  );
  assert.equal(findAppSwitch(tree, "dev.aiauto.fixture").bounds.top, 301);
  assert.equal(findAppSwitch(tree, "com.example.missing"), undefined);
});

test("a clipped row without its switch never borrows a neighbour's switch", () => {
  const tree = appList(
    appRow(232, "Device Fixture", "dev.aiauto.fixture", false),
    appRow(301, "Clock", "com.google.android.deskclock"),
  );
  assert.equal(findAppSwitch(tree, "dev.aiauto.fixture"), undefined);
});

test("the pairing code is read only from its own card and never leaves in a report", () => {
  const sheet = (code) => screen(
    node("[22,200][298,220]", { text: "654321" }),
    node("[40,337][280,392]", {}, [
      node("[40,337][116,355]", { text: labels.codeLabel }),
      node("[40,362][280,392]", { text: code }),
    ]),
  );
  assert.equal(findPairingCode(sheet("012345"), labels.codeLabel), "012345");
  assert.equal(findPairingCode(sheet("01234"), labels.codeLabel), undefined);
  assert.equal(findPairingCode(screen(node("[0,0][9,9]", { text: "012345" })), labels.codeLabel), undefined);
  assert.equal(redactCodes("code 012345 rejected"), "code <redacted> rejected");
});

test("an empty or truncated hierarchy is an error, not an empty screen", () => {
  assert.throws(() => parseHierarchy("ERROR: could not get idle state."), /malformed/);
  assert.equal(parseHierarchy(`<hierarchy>${node("[0,0][1,1]", { text: "A&amp;B&#10;C" })}</hierarchy>`)
    .children[0].attributes.text, "A&B\nC");
});

test("service state needs this service bound and not crashed", () => {
  const component = "dev.aiauto.android/dev.aiauto.android.accessibility.AiAutomationAccessibilityService";
  const dump = (bound, crashed) =>
    `     Bound services:{${bound}}\n     Enabled services:{{${component}}}\n` +
    `     Binding services:{}\n     Crashed services:{${crashed}}\n`;
  const service = (label) => `Service[label=${label}, feedbackType[FEEDBACK_GENERIC], capabilities=161]`;
  assert.deepEqual(parseServiceState(dump(service(labels.serviceLabel), ""), labels.serviceLabel),
    { bound: true, crashed: false });
  assert.equal(parseServiceState(dump(service("Other"), ""), labels.serviceLabel).bound, false);
  assert.equal(parseServiceState(dump("", ""), labels.serviceLabel).bound, false);
  assert.equal(parseServiceState(dump("", `{${component}}`), labels.serviceLabel).crashed, true);
});

test("stored settings distinguish never saved, consented and revoked", () => {
  assert.deepEqual(parseStoredSettings(""), { disclosureAccepted: false, targetPackages: [] });
  const saved = `<map><boolean name="disclosure-accepted" value="true" />
    <set name="target-packages"><string>dev.aiauto.fixture</string><string>com.android.settings</string></set></map>`;
  assert.deepEqual(parseStoredSettings(saved),
    { disclosureAccepted: true, targetPackages: ["com.android.settings", "dev.aiauto.fixture"] });
  assert.deepEqual(
    parseStoredSettings(`<map><boolean name="disclosure-accepted" value="true" /><set name="target-packages" /></map>`),
    { disclosureAccepted: true, targetPackages: [] },
  );
});

test("arguments reject real devices, unknown options and the App itself", () => {
  assert.throws(() => requireDisposableEmulator("R58M12345"), /only disposable emulators/);
  assert.doesNotThrow(() => requireDisposableEmulator("emulator-5554"));
  const parsed = parseArguments(["provision", "--device", "emulator-5554", "--target-packages=a.b, c.d"]);
  assert.deepEqual(parsed.targetPackages, ["a.b", "c.d"]);
  assert.throws(() => parseArguments(["provision"]), /Usage/);
  assert.throws(() => parseArguments(["provision", "--device", "emulator-5554", "--code", "1"]), /Usage/);
  assert.throws(
    () => parseArguments(["provision", "--device", "emulator-5554", "--target-packages", "dev.aiauto.android"]),
    /excludes itself/,
  );
});
