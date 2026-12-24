import { expect, test, type Page } from '@playwright/test';

const repo = 'ZhezhengJiuhan/keepsite_network-coding';
const api = `https://api.github.com/repos/${repo}/releases/latest`;
const mirror = '**/api/android/releases/latest';
const manifest = (versionName = '0.2.3') => ({
  applicationId: 'io.github.youxiangyu.keepsite', versionName, versionCode: 9,
  artifact: `keepsite-v${versionName}-android.apk`, bytes: 12582912, sha256: 'a'.repeat(64),
  certificateSha256: 'a13e743fd6754fddbe15c96e602d6bec10c6ba85019ea3c73488df25a802ca04',
  sourceCommit: '2'.repeat(40), notes: '本次更新了票夹。', minSdk: 26, apiBaseUrl: 'https://keepsite.space',
});
const mirrorUrl = (version: string) => `/api/android/releases/${manifest(version).sha256}/${manifest(version).artifact}`;
const downloadLink = (page: Page) => page.getByRole('link', { name: '下载最新版 APK' });
const asset = (tag: string) => ({
  name: 'keepsite.apk', size: 32, state: 'uploaded',
  browser_download_url: `https://github.com/${repo}/releases/download/${tag}/keepsite.apk`,
});
const github = (tag: string) => ({ tag_name: tag, body: 'GitHub 版本说明', assets: [asset(tag)], draft: false, prerelease: false });

async function queryAgain(page: Page) {
  if (page.url() === 'about:blank') return page.goto('/download/android');
  await Promise.all([
    page.waitForResponse(api), page.waitForResponse(mirror),
    page.getByRole('button', { name: '重新查询版本' }).click(),
  ]);
}

// The original flows exercise an installation where the mirror is not configured yet.
test.beforeEach(async ({ page }) => {
  await page.route(mirror, route => route.fulfill({ status: 404, json: {} }));
});

for (const width of [390, 1440]) {
  test(`anonymous download flow at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 844 });
    await page.route('**/api/auth/session', route => route.fulfill({ json: {
      authenticated: false, configured: true, providers: { email: true, google: false },
    } }));
    let tag = 'v2';
    await page.route(api, route => route.fulfill({ json: { tag_name: tag, body: '20261120 之前的版本需要先手动安装一次。\n修复 #123。', assets: [asset(tag)] } }));
    await page.goto('/login');
    await page.getByRole('link', { name: '下载 Android App' }).click();
    const download = page.getByRole('link', { name: '下载最新版 APK' });
    await expect(download).toHaveAttribute('href', asset(tag).browser_download_url);
    await expect(page.getByText('20261120 之前的版本需要先手动安装一次。', { exact: false })).toBeHidden();
    await page.getByText('版本说明', { exact: true }).click();
    await expect(page.locator('details.release-notes > p')).toHaveText('20261120 之前的版本需要先手动安装一次。\n修复 #123。');
    await expect(page.locator('details.release-notes > p')).toBeVisible();
    await page.route(asset(tag).browser_download_url, route => route.fulfill({ headers: {
      'Content-Disposition': 'attachment; filename="keepsite.apk"',
    }, body: 'test apk' }));
    const [file] = await Promise.all([page.waitForEvent('download'), download.click()]);
    expect(file.suggestedFilename()).toBe('keepsite.apk');
    tag = 'v3';
    await page.reload();
    await expect(download).toHaveAttribute('href', asset(tag).browser_download_url);
    await page.getByRole('link', { name: '返回登录页' }).click();
    await expect(page.getByRole('heading', { name: '欢迎回来' })).toBeVisible();
  });
}

test('release failures and unavailable releases never offer an old APK', async ({ page }) => {
  let status = 503;
  let payload = {};
  await page.route(api, route => route.fulfill({ status, json: payload }));
  await page.goto('/download/android');
  await expect(page.getByRole('alert')).toContainText('503');
  status = 404;
  await page.getByRole('button', { name: '重试' }).click();
  await expect(page.getByRole('status')).toContainText('尚无正式版本');
  status = 200;
  for (const release of [{ draft: true }, { prerelease: true }, { assets: [] }]) {
    payload = { tag_name: 'v4', assets: [asset('v4')], ...release };
    await page.reload();
    await expect(page.getByRole('status')).toContainText('暂时无法下载');
    await expect(page.getByRole('link', { name: '下载最新版 APK' })).toHaveCount(0);
  }
});

test('download from Mine shows the official QR, size and account return path', async ({ page }) => {
  await page.route(api, route => route.fulfill({ json: { tag_name: 'v2', assets: [{ ...asset('v2'), size: 12582912 }] } }));
  await page.goto('/download/android?from=mine');
  await expect(page.getByText('安装包 12.0 MiB')).toBeVisible();
  await expect(page.locator('.download-qr svg')).toBeVisible();
  await expect(page.getByRole('link', { name: '返回我的' })).toHaveAttribute('href', '/mine');
  await page.setViewportSize({ width: 390, height: 844 });
  await expect(page.locator('.download-qr')).toBeHidden();
  await page.goto('/download/android?from=https://example.invalid');
  await expect(page.getByRole('link', { name: '返回登录页' })).toHaveAttribute('href', '/login');
});

test('both metadata requests start before either replies, omit credentials, and fetch only the chosen APK', async ({ page, baseURL }) => {
  await page.context().addCookies([{ name: 'private_session', value: 'test-only', url: baseURL! }]);
  const started = new Set<string>();
  const requests: string[] = [];
  let release!: () => void;
  const gate = new Promise<void>(resolve => { release = resolve; });
  const url = mirrorUrl('0.2.10');
  await page.route('**/*.apk', async route => {
    requests.push(route.request().url());
    // The API owns the signed redirect. Keep this browser test fully isolated from object storage.
    await route.fulfill({ body: 'test apk', headers: { 'content-disposition': 'attachment; filename="keepsite-v0.2.10-android.apk"' } });
  });
  for (const path of [api, mirror]) await page.route(path, async route => {
    const headers = await route.request().allHeaders();
    expect(headers.cookie).toBeUndefined();
    expect(headers.authorization).toBeUndefined();
    expect(headers['x-csrf-token']).toBeUndefined();
    started.add(path);
    await gate;
    await route.fulfill({ json: path === api ? github('v0.2.9') : {
      ...manifest('0.2.10'), url: 'https://example.invalid/rogue.apk', browser_download_url: 'javascript:alert(1)',
    } });
  });
  await page.goto('/download/android?from=about');
  try {
    await expect.poll(() => started.size, { timeout: 3000 }).toBe(2);
    await expect(downloadLink(page)).toHaveCount(0);
  } finally { release(); }
  await expect(downloadLink(page)).toHaveAttribute('href', url);
  await expect(page.getByText('下载来源 Amazon S3')).toBeVisible();
  await expect(page.locator('.release-notes p')).toHaveText(manifest().notes);
  await expect(page.getByRole('link', { name: '返回介绍页' })).toHaveAttribute('href', '/about');
  expect(requests).toEqual([]);
  const [download] = await Promise.all([page.waitForEvent('download'), downloadLink(page).click()]);
  expect(download.suggestedFilename()).toBe('keepsite-v0.2.10-android.apk');
  expect(requests).toEqual([new URL(url, baseURL).href]);
});

test('newer GitHub releases win numerically and an equal version always uses GitHub', async ({ page }) => {
  let tag = 'v0.10.1';
  let version = '0.9.12';
  await page.route(api, route => route.fulfill({ json: github(tag) }));
  await page.route(mirror, route => route.fulfill({ json: manifest(version) }));
  for (const [candidate, backup] of [['v0.10.1', '0.9.12'], ['v0.2.3', '0.2.3'], ['v2', '2.0.0']]) {
    tag = candidate;
    version = backup;
    await page.goto('/download/android');
    await expect(downloadLink(page)).toHaveAttribute('href', asset(tag).browser_download_url);
    await expect(page.getByText('下载来源 GitHub Releases')).toBeVisible();
    await expect(page.locator('.release-notes p')).toHaveText('GitHub 版本说明');
  }
});

for (const slow of [api, mirror]) test(`metadata timeout isolates a stalled ${slow === api ? 'GitHub' : 'S3'} response`, async ({ page }) => {
  let release!: () => void;
  const hold = new Promise<void>(resolve => { release = resolve; });
  const healthy = slow === api ? mirror : api;
  await page.route(slow, async route => {
    await hold;
    await route.fulfill({ json: slow === api ? github('v9') : manifest('9.0.0') }).catch(() => {});
  });
  await page.route(healthy, route => route.fulfill({ json: healthy === api ? github('v2') : manifest() }));
  const url = healthy === api ? asset('v2').browser_download_url : mirrorUrl('0.2.3');
  try {
    await page.goto('/download/android');
    await expect(downloadLink(page)).toHaveAttribute('href', url, { timeout: 7000 });
  } finally { release(); }
  await expect(downloadLink(page)).toHaveAttribute('href', url);
});

test('invalid, ambiguous or mismatched GitHub APKs cannot defeat a usable mirror', async ({ page }) => {
  const tag = 'v0.9.0';
  const valid = asset(tag);
  let payload: unknown;
  await page.route(api, route => route.fulfill({ json: payload }));
  await page.route(mirror, route => route.fulfill({ json: manifest() }));
  for (const patch of [
    { draft: true }, { prerelease: true }, { tag_name: 'v0.9.0-rc.1', assets: [asset('v0.9.0-rc.1')] },
    { assets: [] }, { assets: [valid, valid] }, { assets: [{ ...valid, state: 'new' }] },
    { assets: [{ ...valid, size: 0 }] }, { assets: [{ ...valid, size: '10' }] },
    { assets: [{ ...valid, browser_download_url: asset('v0.8.9').browser_download_url }] },
    { assets: [{ ...valid, browser_download_url: valid.browser_download_url + '?redirect=bad' }] },
    { assets: [{ ...valid, browser_download_url: valid.browser_download_url.replace('github.com', 'github.com.example.invalid') }] },
    { assets: [{ ...valid, name: 'x%2Fy.apk', browser_download_url: valid.browser_download_url.replace('keepsite.apk', 'x%2Fy.apk') }] },
    { assets: [{ ...valid, name: 'keepsite-v0.1.0-android.apk',
      browser_download_url: valid.browser_download_url.replace('keepsite.apk', 'keepsite-v0.1.0-android.apk') }] },
  ]) {
    payload = { ...github(tag), ...patch };
    await queryAgain(page);
    await expect(downloadLink(page)).toHaveAttribute('href', mirrorUrl('0.2.3'));
  }
});

test('malformed or untrusted S3 manifests cannot override a valid GitHub APK', async ({ page }) => {
  let payload: unknown;
  const tag = 'v0.2.2';
  await page.route(api, route => route.fulfill({ json: github(tag) }));
  await page.route(mirror, route => route.fulfill({ json: payload }));
  for (const patch of [
    { applicationId: 'another.app' }, { versionCode: 0 }, { minSdk: 25 }, { bytes: 268435457 },
    { versionName: '3', artifact: 'keepsite-v3-android.apk' }, { versionName: '0.2.3-beta' },
    { prerelease: true }, { draft: true }, { artifact: '../wrong.apk' }, { artifact: 'keepsite-v0.2.4-android.apk' },
    { sha256: 'a'.repeat(63) }, { sourceCommit: 'z'.repeat(40) }, { certificateSha256: 'b'.repeat(64) },
    { apiBaseUrl: 'https://example.invalid' }, { notes: null }, { notes: '长'.repeat(20001) }, { notes: 'invalid\0' },
    { notes: '不应展示 x-AmZ-Security-Token=private-placeholder' },
  ]) {
    payload = { ...manifest(), ...patch };
    await queryAgain(page);
    await expect(downloadLink(page)).toHaveAttribute('href', asset(tag).browser_download_url);
    await expect(page.locator('.download-card')).not.toContainText('private-placeholder');
  }
});

test('debug and unsigned builds are never public candidates, including beside a regular APK', async ({ page }) => {
  const tag = 'v0.9.0';
  const release = github(tag);
  const named = (name: string) => ({ ...asset(tag), name, browser_download_url: `https://github.com/${repo}/releases/download/${tag}/${name}` });
  await page.route(api, route => route.fulfill({ json: release }));
  await page.route(mirror, route => route.fulfill({ json: manifest() }));
  for (const file of ['keepsite-v0.9.0-android-debug.apk', 'keepsite-release-unsigned.apk', 'keepsite-androidTest.apk', 'other.apk']) {
    release.assets = [named(file)];
    await queryAgain(page);
    await expect(downloadLink(page)).toHaveAttribute('href', mirrorUrl('0.2.3'));
  }
  release.assets = [named('app-DEBUG.apk'), named('keepsite.apk'), named('app-unsigned.apk')];
  await queryAgain(page);
  await expect(downloadLink(page)).toHaveAttribute('href', asset(tag).browser_download_url);
  await expect(page.locator('a[href$=".apk"]')).toHaveCount(1);
});

test('public 401s never start a sign-in flow and a missing APK does not hide a retryable source failure', async ({ page }) => {
  let gh = 401;
  let s3 = 401;
  await page.route(api, route => route.fulfill({ status: gh, json: { ...github('v3'), assets: [] } }));
  await page.route(mirror, route => route.fulfill({ status: s3, json: manifest() }));
  await page.goto('/download/android');
  const error = page.getByRole('alert');
  await expect(error).toContainText('GitHub 返回 HTTP 401');
  await expect(error).toContainText('S3 返回 HTTP 401');
  await expect(downloadLink(page)).toHaveCount(0);
  gh = 200;
  await page.getByRole('button', { name: '重试' }).click();
  await expect(error).not.toContainText('GitHub');
  await expect(error).toContainText('S3 返回 HTTP 401');
  await expect(downloadLink(page)).toHaveCount(0);
  gh = 401;
  s3 = 200;
  await page.getByRole('button', { name: '重试' }).click();
  await expect(downloadLink(page)).toHaveAttribute('href', mirrorUrl('0.2.3'));
  await expect(page).toHaveURL(/\/download\/android$/);
});

test('only an exact GitHub and S3 binary match offers an opt-in alternate link without prefetching either APK', async ({ page }) => {
  const release = manifest();
  const tag = 'v' + release.versionName;
  const file = { ...asset(tag), name: release.artifact, size: release.bytes, digest: 'sha256:' + release.sha256,
    browser_download_url: asset(tag).browser_download_url.replace('keepsite.apk', release.artifact) };
  let current = file;
  const requests: string[] = [];
  await page.route(api, route => route.fulfill({ json: { ...github(tag), assets: [current] } }));
  await page.route(mirror, route => route.fulfill({ json: release }));
  await page.route('**/*.apk', route => {
    requests.push(route.request().url());
    return route.fulfill({ headers: { 'content-disposition': 'attachment; filename="' + release.artifact + '"' }, body: 'test apk' });
  });
  await page.goto('/download/android');
  const fallback = page.getByRole('link', { name: '从 S3 下载同一安装包' });
  await expect(downloadLink(page)).toHaveAttribute('href', file.browser_download_url);
  await expect(fallback).toBeHidden();
  expect(requests).toEqual([]);
  await Promise.all([page.waitForEvent('download'), downloadLink(page).click()]);
  expect(requests).toEqual([file.browser_download_url]);
  await page.getByText('下载遇到问题？').click();
  await expect(fallback).toHaveAttribute('href', mirrorUrl(release.versionName));
  expect(requests).toHaveLength(1);
  await Promise.all([page.waitForEvent('download'), fallback.click()]);
  expect(requests).toEqual([file.browser_download_url, new URL(mirrorUrl(release.versionName), page.url()).href]);
  for (const patch of [{ digest: '' }, { digest: 'sha256:' + 'b'.repeat(64) }, { size: file.size + 1 }]) {
    current = { ...file, ...patch };
    await queryAgain(page);
    await expect(downloadLink(page)).toHaveAttribute('href', file.browser_download_url);
    await expect(page.locator('a[href$=".apk"]')).toHaveCount(1);
    await expect(page.locator('.download-fallback')).toHaveCount(0);
  }
  expect(requests).toHaveLength(2);
});

test('refresh drops the old link immediately and retries both sources after a corrupt reply', async ({ page }) => {
  let failed = false;
  await page.route(api, route => failed ? route.fulfill({ status: 503, json: {} }) : route.fulfill({ json: github('v2') }));
  await page.route(mirror, route => failed ? route.fulfill({ body: '{', contentType: 'application/json' }) : route.fulfill({ status: 404 }));
  await page.goto('/download/android');
  await expect(downloadLink(page)).toHaveAttribute('href', asset('v2').browser_download_url);
  failed = true;
  await page.getByRole('button', { name: '重新查询版本' }).click();
  await expect(page.getByRole('alert')).toContainText('503');
  await expect(downloadLink(page)).toHaveCount(0);
  failed = false;
  await page.getByRole('button', { name: '重试' }).click();
  await expect(downloadLink(page)).toHaveAttribute('href', asset('v2').browser_download_url);
});
