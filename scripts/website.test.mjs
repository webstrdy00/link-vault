import assert from "node:assert/strict";
import { existsSync, readFileSync, statSync } from "node:fs";
import { dirname, relative, resolve, sep } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../website/", import.meta.url));
const pages = [
  "index.html",
  "privacy/index.html",
  "account-deletion/index.html",
];
function textContent(html) {
  return html.replace(/<[^>]*>/g, " ").replace(/\s+/g, " ").trim();
}
function sectionText(html, heading) {
  const section = [...html.matchAll(/<section\b[^>]*>([\s\S]*?)<\/section>/g)]
    .find((match) => heading.test(match[1]));
  assert.ok(section, `Missing section: ${heading}`);
  return textContent(section[1]);
}
function assertApprovedExternalUrls(source) {
  const approved = new Set([
    "https://linkfilebox.com",
    "https://api.linkfilebox.com/functions/v1/library-api/v1/web-account",
    "https://accounts.google.com/gsi/client",
  ].map((value) => new URL(value).href));
  const urls = [...source.matchAll(/["'`](https?:\/\/[^"'`]*)["'`]/g)]
    .map((match) => match[1]);
  assert.ok(urls.length > 0);
  for (const value of urls) {
    const url = new URL(value);
    assert.ok(
      approved.has(url.href),
      `Unexpected external dependency: ${value}`,
    );
  }
}
test("offline app notice preserves the canonical deletion and recovery limitations", () => {
  const xml = readFileSync(
    new URL("../android/app/src/main/res/values/strings.xml", import.meta.url),
    "utf8",
  );
  const strings = new Map(
    [...xml.matchAll(/<string name="([^"]+)">([\s\S]*?)<\/string>/g)]
      .map((match) => [match[1], match[2]]),
  );
  const value = (name) => {
    assert.ok(strings.has(name), `Missing native privacy text: ${name}`);
    return strings.get(name);
  };
  assert.match(value("privacy_status"), /확정 개인정보 처리방침이 아닙니다/);
  assert.match(value("privacy_operator"), /support@linkfilebox\.com/);
  assert.match(value("privacy_data"), /이미지와 결과는 서버에 업로드/);
  assert.match(value("privacy_deletion"), /Google 계정은 삭제되지 않습니다/);
  assert.match(value("privacy_retention_targets"), /보장하지 않습니다/);
  assert.match(value("privacy_retention_records"), /내보내기 확인/);
  assert.match(value("privacy_retention_backups"), /검증 증거가 있을 때/);
  assert.match(value("privacy_retention_backups"), /자동 정리하지 않습니다/);
  assert.match(value("privacy_retention_backups"), /삭제 요청을 다시 반영/);
  assert.match(value("privacy_requests"), /본인 확인이 필요/);
  const notice = [...strings].filter(([name]) => name.startsWith("privacy_"))
    .map(([, text]) => text).join("\n");
  assert.doesNotMatch(notice, /[A-Z0-9._%+-]+@gmail\.com/i);
});
for (const name of pages) {
  const file = resolve(root, name);
  const html = readFileSync(file, "utf8");
  test(`${name}: links resolve inside published site and contact uses public address`, () => {
    const links = [...html.matchAll(/\b(?:href|src)="([^"]+)"/g)].map((m) =>
      m[1]
    );
    assert.ok(links.length > 0);
    for (const link of links) {
      if (link.startsWith("mailto:")) {
        assert.equal(link.slice(7).split("?")[0], "support@linkfilebox.com");
        continue;
      }
      assert.doesNotMatch(
        link,
        /^(?:[a-z]+:|\/\/)/i,
        "Unexpected external dependency",
      );
      const [path, fragment] = link.split("#");
      let target = resolve(
        dirname(file),
        decodeURIComponent(path || name.split("/").at(-1)),
      );
      const rel = relative(root, target);
      assert.ok(rel !== ".." && !rel.startsWith(`..${sep}`));
      assert.ok(existsSync(target), `${name}: missing ${link}`);
      if (statSync(target).isDirectory()) {
        target = resolve(target, "index.html");
      }
      assert.ok(statSync(target).isFile());
      if (fragment) {
        assert.ok(readFileSync(target, "utf8").includes(`id="${fragment}"`));
      }
    }
  });
  test(`${name}: review gate and accessible contact guidance remain explicit`, () => {
    assert.match(html, /<html\s+lang="ko"/);
    assert.match(html, /name="viewport"/);
    assert.match(html, /name="robots"\s+content="noindex,nofollow"/);
    assert.equal([...html.matchAll(/<h1(?:\s|>)/g)].length, 1);
    assert.match(html, /<main\s+id="main"/);
    assert.match(html, /검토본/);
    assert.doesNotMatch(html, /<iframe\b|<form\b|@gmail\.com|\bon[a-z]+\s*=/i);
    const scripts = [...html.matchAll(/<script\b[^>]*>[\s\S]*?<\/script>/gi)]
      .map((match) => match[0]);
    assert.deepEqual(
      scripts,
      name === "account-deletion/index.html"
        ? ['<script type="module" src="./account-deletion.js"></script>']
        : [],
      "Only the account deletion page may load its exact local module",
    );
  });
}
test("account deletion module allows only the user-triggered Google authentication loader, not tracking", () => {
  const source = readFileSync(
    resolve(root, "account-deletion/account-deletion.js"),
    "utf8",
  );
  assertApprovedExternalUrls(source);
  assert.equal([...source.matchAll(/createElement\("script"\)/g)].length, 1);
  assert.match(source, /script\.src = GIS_URL;/);
  assert.match(
    source,
    /if \(!await controller\.start\(purpose\)\) return;[\s\S]*?await loadGoogleButton\(\)/,
  );
  assert.doesNotMatch(
    source,
    /\b(?:localStorage|sessionStorage|indexedDB|sendBeacon)\b|document\.cookie|console\.|googletagmanager|google-analytics|gtag\(/i,
  );
  assert.doesNotMatch(source, /\bimport\b|eval\s*\(|new Function\b/);
});
test("external URL checks reject credentials, unapproved origins and modified resource URLs", () => {
  for (
    const url of [
      "https://linkfilebox.com@tracker.example/collect",
      "https://user:password@linkfilebox.com/",
      "https://:password@linkfilebox.com/",
      "https://linkfilebox.com.evil.test/collect",
      "https://linkfilebox.com。tracker.example/collect",
      "https://linkfilebox.com:444/",
      "http://linkfilebox.com/",
      "https://api.linkfilebox.com/functions/v1/library-api/v1/web-account/collect",
      "https://accounts.google.com/gsi/client?tracking=true",
    ]
  ) {
    assert.throws(
      () => assertApprovedExternalUrls(`fetch("${url}")`),
      /Unexpected URL credentials|Unexpected external dependency/,
      `Must reject the complete URL: ${url}`,
    );
  }
});
test("deletion notice requires authenticated intent, not an email or a new account", () => {
  const html = readFileSync(
    resolve(root, "account-deletion/index.html"),
    "utf8",
  );
  const text = textContent(html);
  const web = sectionText(html, /앱에 접근할 수 없을 때/);
  assert.match(web, /Google 재인증/);
  assert.match(web, /가입할 때 사용한 Google 계정/);
  assert.match(web, /신규 가입[^.]*만들지 않습니다/);
  assert.match(web, /메일 발송만으로[^.]*자동 삭제하지 않습니다/);
  assert.match(web, /결과 이메일[^.]*보내지 않습니다/);
  assert.match(text, /Google 계정 자체[^.]*아닙니다/);
  assert.match(text, /비밀번호·인증 코드·세션 토큰·신분증 사본/);
  assert.doesNotMatch(html, /mailto:[^"]+\?subject=/);
});
test("status is reachable before the collapsed deletion consent and authentication", () => {
  const html = readFileSync(resolve(root, "account-deletion/index.html"), "utf8");
  const controls = html.slice(html.indexOf('id="web-account"'));
  assert.equal(html.match(/href="#web-account"/g)?.length, 1);
  const disclosure = controls.match(/<details>([\s\S]*?)<\/details>/);
  assert.ok(disclosure);
  const status = controls.slice(0, disclosure.index);
  assert.match(status, /id="account-start-status"/);
  assert.doesNotMatch(status, /id="account-(?:consent|start-delete)"/);
  assert.match(disclosure[1], /<summary>계정 삭제 요청<\/summary>/);
  assert.match(disclosure[1], /id="account-consent"[\s\S]*id="account-start-delete"/);
});
test("web deletion keeps opt-in consent and a separate final submission", () => {
  const html = readFileSync(
    resolve(root, "account-deletion/index.html"),
    "utf8",
  );
  const consent = html.match(/<input\b[^>]*id="account-consent"[^>]*>/)?.[0];
  assert.ok(consent);
  assert.match(consent, /type="checkbox"/);
  assert.match(consent, /aria-describedby="account-consent-note"/);
  assert.doesNotMatch(consent, /\bchecked(?:\s|=|>)/);
  assert.match(
    html,
    /id="account-consent-note"[^>]*>[\s\S]*?되돌릴 수 없습니다/,
  );
  assert.match(html, /id="account-send"[^>]*\bhidden\b[^>]*\bdisabled\b/);
  assert.match(html, /id="account-start-status"[^>]*type="button"/);
  const web = sectionText(html, /앱에 접근할 수 없을 때/);
  assert.match(web, /인증 후 최종 삭제 요청 보내기[^.]*요청이 전송/);
  assert.match(web, /상태 조회만[^.]*삭제 동의가 필요하지 않습니다/);
});
test("web deletion distinguishes uncertain submission and in-progress work from completion", () => {
  const html = readFileSync(
    resolve(root, "account-deletion/index.html"),
    "utf8",
  );
  const web = sectionText(html, /앱에 접근할 수 없을 때/);
  assert.match(web, /응답이 끊기면[^.]*접수되었을 수도/);
  assert.match(web, /오류·접수·처리 중[^.]*완료가 아니/);
  assert.match(web, /새 Google 인증[^.]*진행 상태/);
  assert.match(web, /취소[^.]*요청을 철회하지 않습니다/);
  assert.match(
    html,
    /id="account-message"[^>]*role="status"[^>]*aria-live="polite"/,
  );
  assert.match(html, /id="account-result"\s+hidden/);
});
test("retention targets are not maximums and unverified server snapshots remain preserved", () => {
  const privacy = readFileSync(resolve(root, "privacy/index.html"), "utf8");
  const deletion = readFileSync(
    resolve(root, "account-deletion/index.html"),
    "utf8",
  );
  const retention = sectionText(privacy, /보관과 삭제/);
  const scope = sectionText(deletion, /삭제 범위와 소요 시간/);
  for (const text of [retention, scope]) {
    assert.match(text, /72시간[^.]*목표/);
    assert.match(text, /30일 순환 목표/);
    assert.match(text, /최대 보관 기간[^.]*보장하지|최대 보관 기간이 아닙니다/);
    assert.match(text, /서버 밖 독립 복원 검증[^.]*확인/);
    assert.match(text, /최근 7개·30일 기준/);
    assert.match(text, /검증 증거가 없어[^.]*스냅샷을 모두 보존/);
  }
  assert.match(
    retention,
    /마지막 검증 복구본[^.]*삭제 원장[^.]*예외 보존[^.]*운영 경고/,
  );
  assert.match(retention, /복원할 때도[^.]*삭제 요청[^.]*다시 적용/);
  assert.match(retention, /파일 생성·암호화[^.]*복원 검증이 되지는 않습니다/);
});
test("record cleanup and web status expiry are conditional, not deletion guarantees", () => {
  const html = readFileSync(resolve(root, "privacy/index.html"), "utf8");
  const retention = sectionText(html, /보관과 삭제/);
  const requests = sectionText(html, /요청 방법/);
  assert.match(retention, /삭제 완료 기한이 아닙니다/);
  assert.match(retention, /API 요청 기록: 7일/);
  assert.match(retention, /요청 빈도 제한 기록: 1일/);
  assert.match(retention, /첨부 정리 기록: 완료 후 30일/);
  assert.match(
    retention,
    /삭제 표식·완료된 계정 삭제 작업: 30일[^.]*내보내기 확인/,
  );
  assert.match(retention, /확인되지 않으면 더 오래 보관/);
  assert.match(
    retention,
    /진행 중인 계정 삭제 작업[^.]*기간만으로 삭제하지 않습니다/,
  );
  assert.match(requests, /해시값[^.]*삭제 작업/);
  assert.match(requests, /웹 재인증 토큰[^.]*서버에 저장하지 않습니다/);
  assert.match(requests, /완료 후 30일[^.]*조회 연결[^.]*정리 대상/);
  assert.match(requests, /진행 중인 작업[^.]*완료될 때까지 유지/);
  assert.match(requests, /조회 기록을 찾지 못[^.]*삭제 완료를 뜻하지 않습니다/);
});
test("policy remains canonical and unresolved policy details stay gated, not deployed features", () => {
  const privacy = readFileSync(resolve(root, "privacy/index.html"), "utf8");
  const unresolved = sectionText(privacy, /확정 전인 사항/);
  assert.match(textContent(privacy), /최신 안내의 기준[^.]*이 페이지/);
  assert.match(unresolved, /개인정보 담당자/);
  assert.match(unresolved, /본인 확인·권리 요청/);
  assert.match(unresolved, /운영 로그[^.]*수집 범위/);
  assert.match(unresolved, /국외 이전 근거[^.]*고지·동의/);
  assert.match(unresolved, /문의 메일[^.]*백업[^.]*보관·파기 기준/);
  assert.match(unresolved, /처리 근거·이용자 권리·분쟁 구제/);
  assert.match(unresolved, /시행일/);
});
test("account deletion page follows dark mode with readable colors and leaves other pages light", () => {
  const css = readFileSync(resolve(root, "site.css"), "utf8").replace(/\r\n/g, "\n");
  const dark = css.match(
    /@media screen and \(prefers-color-scheme: dark\) \{\n {2}:root:has\(\.account-deletion\) \{([\s\S]*?)\n {2}\}/,
  );
  assert.ok(dark, "Missing dark colors for the account deletion page");
  assert.equal([...css.matchAll(/prefers-color-scheme/g)].length, 1);
  for (const name of pages) {
    assert.equal(
      /<body class="account-deletion">/.test(readFileSync(resolve(root, name), "utf8")),
      name === "account-deletion/index.html",
    );
  }
  assert.match(dark[1], /color-scheme: dark;/);
  const colors = (block) =>
    Object.fromEntries(
      [...block.matchAll(/--([\w-]+): (#[0-9a-f]{6}|white);/g)]
        .map(([, name, value]) => [name, value === "white" ? "#ffffff" : value]),
    );
  const light = colors(css.match(/^:root \{([\s\S]*?)\n\}/)[1]);
  const night = colors(dark[1]);
  assert.deepEqual(Object.keys(night), Object.keys(light));
  const luminance = (hex) =>
    [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16) / 255)
      .map((c) => c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4)
      .reduce((sum, c, i) => sum + c * [0.2126, 0.7152, 0.0722][i], 0);
  const contrast = (a, b) => {
    const [high, low] = [luminance(a), luminance(b)].sort((x, y) => y - x);
    return (high + 0.05) / (low + 0.05);
  };
  for (const [scheme, c] of Object.entries({ light, night })) {
    for (
      const [front, back, minimum] of [
        ["navy", "paper", 4.5],
        ["navy", "surface", 4.5],
        ["navy", "tint", 4.5],
        ["navy", "draft", 4.5],
        ["muted", "paper", 4.5],
        ["muted", "surface", 4.5],
        ["accent", "paper", 4.5],
        ["accent", "surface", 4.5],
        ["accent", "tint", 3],
        ["draft-line", "draft", 3],
        ["danger", "surface", 3],
        ["danger", "tint", 3],
      ]
    ) {
      const ratio = contrast(c[front], c[back]);
      assert.ok(ratio >= minimum, `${scheme}: ${front} on ${back} is ${ratio.toFixed(2)}:1`);
    }
    assert.ok(contrast("#ffffff", c["danger-fill"]) >= 4.5, `${scheme}: delete button text`);
  }
  // A literal color outside the palette would stay light on the dark page.
  const rules = css.slice(css.indexOf("* {"), css.indexOf("@media print"));
  assert.deepEqual(rules.match(/#[0-9a-f]{3,8}\b|\b(?:white|black)\b/g), ["white"]);
});
