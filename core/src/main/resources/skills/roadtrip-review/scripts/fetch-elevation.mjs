// SPDX-License-Identifier: MIT
// Vendored from lulu-road-trip-planner (MIT; see LICENSE.lulu.md). Usage: node scripts/fetch-elevation.mjs <trip-directory>
/**
 * 用公开 DEM(Open Topo Data)给已取到的路线几何补海拔。
 *
 * 用法:
 *   node scripts/fetch-elevation.mjs <trip-directory> [--spacing 400] [--dataset srtm30m]
 *        [--base https://api.opentopodata.org] [--force] [--json]
 *
 * 要点:
 *   - 只读 routes/*.json,把海拔写回同一个文件的 elevationsMeters(与几何等长),
 *     并在行程目录写一份 elevation.json 摘要;不改 trip.json,所以不产生新修订。
 *   - 高德几何是 GCJ-02,DEM 要 WGS84:查询前逐点换算,数组仍与原始几何一一对应。
 *   - 每 100 个点一次请求,两次之间隔 1.1 秒(公共实例限 1 次/秒、1000 次/天);
 *     默认每 400 米采一个样,中间的点按累计距离线性内插,采样间隔写进摘要。
 *   - 一段拿不到就记这一段失败,不写半份数组;别的段照常。
 *   - DEM 是地表不是路面:隧道、桥梁、路堑会有偏差,结论要写清。
 */
import { readFile, readdir, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { gcj02ToWgs84, haversineKm } from '../lib/geo.mjs';

export const DEFAULT_BASE = 'https://api.opentopodata.org';
/** 每个数据集的名义分辨率(米),写进摘要。 */
export const RESOLUTION = { srtm90m: 90, srtm30m: 30, aster30m: 30, mapzen: 30, eudem25m: 25 };
export const MAX_LOCATIONS = 100;
/** 公共实例限 1 次/秒,留一点余量。 */
export const GAP_MS = 1100;

const DEFAULT_SPACING = 400;
const round1 = (value) => Number(Number(value).toFixed(1));

const defaultSleep = (ms) => new Promise((done) => setTimeout(done, ms));

/** 累计距离(公里),用于采样与内插。 */
export function cumulativeKm(points) {
  const out = [0];
  for (let i = 1; i < points.length; i += 1) out.push(out[i - 1] + haversineKm(points[i - 1], points[i]));
  return out;
}

/** 按间距挑采样点的下标:一定含首尾,相邻采样点之间不小于 spacing 米。 */
export function sampleIndices(points, spacingMeters) {
  if (!(spacingMeters > 0)) throw new Error('采样间距要是正数');
  const distance = cumulativeKm(points);
  const indices = [0];
  let last = 0;
  for (let i = 1; i < points.length; i += 1) {
    if ((distance[i] - distance[last]) * 1000 >= spacingMeters) {
      indices.push(i);
      last = i;
    }
  }
  if (indices[indices.length - 1] !== points.length - 1) indices.push(points.length - 1);
  return indices;
}

/** 把采样点的海拔按累计距离线性内插到每个几何点,长度与 points 相同。 */
export function interpolateElevations(points, indices, values) {
  if (indices.length !== values.length) throw new Error('采样下标与海拔个数不一致');
  const distance = cumulativeKm(points);
  const out = new Array(points.length);
  let k = 0;
  for (let i = 0; i < points.length; i += 1) {
    while (k + 1 < indices.length && indices[k + 1] <= i) k += 1;
    if (indices[k] === i) {
      out[i] = values[k];
      continue;
    }
    const from = indices[k];
    const to = indices[k + 1] ?? from;
    if (to === from) {
      out[i] = values[k];
      continue;
    }
    const span = distance[to] - distance[from];
    const t = span > 0 ? (distance[i] - distance[from]) / span : 0;
    out[i] = values[k] + (values[k + 1] - values[k]) * t;
  }
  return out;
}

/** 一段路的海拔统计:最高点、最低点、累计爬升与下降。 */
export function summarize(points, elevations) {
  let min = Infinity;
  let max = -Infinity;
  let maxAt = -1;
  let gain = 0;
  let loss = 0;
  for (let i = 0; i < elevations.length; i += 1) {
    const value = elevations[i];
    if (typeof value !== 'number' || !Number.isFinite(value)) continue;
    if (value > max) {
      max = value;
      maxAt = i;
    }
    if (value < min) min = value;
    const previous = elevations[i - 1];
    if (i > 0 && typeof previous === 'number' && Number.isFinite(previous)) {
      const delta = value - previous;
      if (delta > 0) gain += delta;
      else loss -= delta;
    }
  }
  if (maxAt < 0) return { minMeters: null, maxMeters: null, gainMeters: null, lossMeters: null, startMeters: null, endMeters: null, highest: null };
  return {
    minMeters: round1(min),
    maxMeters: round1(max),
    gainMeters: round1(gain),
    lossMeters: round1(loss),
    startMeters: round1(elevations[0]),
    endMeters: round1(elevations[elevations.length - 1]),
    highest: { index: maxAt, lat: points[maxAt].lat, lon: points[maxAt].lon, meters: round1(max) },
  };
}

async function requestJson(url, { fetchImpl, timeoutMs, sleep }) {
  let last = null;
  for (let attempt = 0; attempt < 3; attempt += 1) {
    if (attempt > 0) await sleep(3000 * attempt);
    let response;
    try {
      response = await fetchImpl(url, { signal: AbortSignal.timeout(timeoutMs) });
    } catch (error) {
      last = error;
      if (!isTransient(error)) throw error;
      continue;
    }
    if (response.status === 429 || response.status >= 500) {
      last = new Error(`HTTP ${response.status}`);
      continue;
    }
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    let data;
    try {
      data = await response.json();
    } catch (error) {
      throw new Error(`DEM 返回的不是 JSON:${error.message}`);
    }
    if (data?.status === 'SERVER_ERROR') {
      last = new Error('DEM 返回 SERVER_ERROR');
      continue;
    }
    return data;
  }
  throw last ?? new Error('DEM 请求失败');
}

function isTransient(error) {
  const code = error?.cause?.code ?? error?.code ?? '';
  if (['ECONNRESET', 'ETIMEDOUT', 'ENOTFOUND', 'EAI_AGAIN', 'UND_ERR_SOCKET', 'UND_ERR_CONNECT_TIMEOUT', 'UND_ERR_HEADERS_TIMEOUT'].includes(code)) return true;
  return error?.name === 'TimeoutError' || /fetch failed/i.test(String(error?.message ?? ''));
}

/** 分批查一批点(WGS84),返回与输入等长的海拔数组。 */
export async function fetchElevations(points, { base = DEFAULT_BASE, dataset = 'srtm30m', fetchImpl = fetch, timeoutMs = 20000, sleep = defaultSleep, onBatch = () => {} } = {}) {
  if (!(dataset in RESOLUTION)) throw new Error(`未知数据集:${dataset}`);
  const out = [];
  for (let start = 0; start < points.length; start += MAX_LOCATIONS) {
    if (start > 0) await sleep(GAP_MS);
    const chunk = points.slice(start, start + MAX_LOCATIONS);
    const locations = chunk.map((point) => `${point.lat.toFixed(6)},${point.lon.toFixed(6)}`).join('|');
    const url = `${base.replace(/\/+$/, '')}/v1/${dataset}?locations=${locations}`;
    const data = await requestJson(url, { fetchImpl, timeoutMs, sleep });
    if (data?.status !== 'OK') throw new Error(`DEM 返回 ${data?.status ?? '未知状态'}${data?.error ? `:${data.error}` : ''}`);
    if (!Array.isArray(data.results) || data.results.length !== chunk.length) {
      throw new Error(`DEM 返回 ${data.results?.length ?? 0} 个点,期望 ${chunk.length}`);
    }
    for (const result of data.results) {
      const value = result?.elevation;
      if (typeof value !== 'number' || !Number.isFinite(value)) throw new Error('DEM 有结果没有海拔值');
      out.push(value);
    }
    onBatch(chunk.length);
  }
  return out;
}

/**
 * 主流程:遍历 routes/*.json,补 elevationsMeters,写 elevation.json。
 * 返回 { ok, provider, dataset, resolutionMeters, queryTime, sampling, requests, legs, failures }。
 */
export async function runElevation({
  tripDir,
  spacing = DEFAULT_SPACING,
  dataset = 'srtm30m',
  base = DEFAULT_BASE,
  force = false,
  fetchImpl = fetch,
  timeoutMs = 20000,
  sleep = defaultSleep,
  now = () => new Date(),
} = {}) {
  if (!tripDir) throw new Error('缺少行程目录');
  const dir = resolve(tripDir);
  const routesDir = join(dir, 'routes');
  let files;
  try {
    files = (await readdir(routesDir)).filter((file) => file.endsWith('.json')).sort();
  } catch (error) {
    throw new Error(`读不到 ${routesDir}:${error.message}(先跑 fetch-amap-route.mjs 取几何)`);
  }
  if (files.length === 0) throw new Error(`${routesDir} 里没有路线文件`);

  const queryTime = now().toISOString();
  const legs = {};
  const failures = [];
  const systems = new Set();
  let requests = 0;

  for (const file of files) {
    const path = join(routesDir, file);
    let route;
    try {
      route = JSON.parse(await readFile(path, 'utf8'));
    } catch (error) {
      failures.push({ file, reason: `不是 JSON:${error.message}` });
      continue;
    }
    const legId = route.legId ?? route.id ?? file.replace(/\.json$/, '');
    const geometry = route.geometry;
    if (!Array.isArray(geometry) || geometry.length < 2) {
      failures.push({ legId, reason: '几何点少于 2 个' });
      continue;
    }
    if (!force && Array.isArray(route.elevationsMeters) && route.elevationsMeters.length === geometry.length) {
      legs[legId] = { ...summarize(geometry, route.elevationsMeters), points: geometry.length, skipped: true };
      continue;
    }

    const coordinateSystem = route.coordinateSystem;
    if (coordinateSystem !== 'GCJ-02' && coordinateSystem !== 'WGS84') {
      failures.push({ legId, reason: `未知坐标系:${coordinateSystem}` });
      continue;
    }
    systems.add(coordinateSystem);

    const wgs = coordinateSystem === 'GCJ-02' ? geometry.map((point) => gcj02ToWgs84(point.lat, point.lon)) : geometry;
    const indices = sampleIndices(geometry, spacing);
    const sampled = indices.map((index) => wgs[index]);

    let values;
    try {
      values = await fetchElevations(sampled, {
        base, dataset, fetchImpl, timeoutMs, sleep,
        onBatch: () => { requests += 1; },
      });
    } catch (error) {
      failures.push({ legId, reason: error.message });
      continue;
    }

    const elevations = interpolateElevations(geometry, indices, values).map(round1);
    route.elevationsMeters = elevations;
    await writeFile(path, `${JSON.stringify(route, null, 2)}\n`, 'utf8');
    legs[legId] = { ...summarize(geometry, elevations), points: geometry.length, samples: indices.length };
  }

  const summary = {
    version: 1,
    provider: 'opentopodata',
    dataset,
    resolutionMeters: RESOLUTION[dataset] ?? null,
    base,
    coordinateSystem: 'WGS84',
    sourceCoordinateSystem: systems.size === 0 ? null : systems.size === 1 ? [...systems][0] : 'mixed',
    queryTime,
    sampling: { spacingMeters: spacing, method: 'linear-between-samples' },
    requests,
    legs,
    failures,
  };
  await writeFile(join(dir, 'elevation.json'), `${JSON.stringify(summary, null, 2)}\n`, 'utf8');
  return { ok: failures.length === 0 && Object.keys(legs).length > 0, ...summary };
}

export function parseArgs(argv) {
  const options = { tripDir: null, spacing: DEFAULT_SPACING, dataset: 'srtm30m', base: DEFAULT_BASE, force: false, json: false };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '--force') options.force = true;
    else if (arg === '--json') options.json = true;
    else if (arg === '--spacing') {
      const value = Number(argv[++i]);
      if (!Number.isFinite(value) || value <= 0) throw new Error('--spacing 要是正数(米)');
      options.spacing = value;
    } else if (arg === '--dataset') {
      const value = argv[++i];
      if (!(value in RESOLUTION)) throw new Error(`未知数据集:${value}(可选:${Object.keys(RESOLUTION).join('、')})`);
      options.dataset = value;
    } else if (arg === '--base') {
      const value = argv[++i];
      if (!value) throw new Error('--base 缺少地址');
      options.base = value;
    } else if (arg.startsWith('-')) {
      throw new Error(`未知选项:${arg}`);
    } else if (options.tripDir === null) {
      options.tripDir = arg;
    } else {
      throw new Error(`多余的参数:${arg}`);
    }
  }
  if (!options.tripDir) throw new Error('缺少行程目录');
  return options;
}

function printResult(result) {
  for (const [legId, leg] of Object.entries(result.legs)) {
    if (leg.skipped) {
      console.log(`- ${legId}:已有海拔,跳过(加 --force 重取)`);
      continue;
    }
    const high = leg.highest ? `,最高 ${leg.highest.meters} m` : '';
    console.log(`- ${legId}:${leg.minMeters}–${leg.maxMeters} m,爬升 ${leg.gainMeters} / 下降 ${leg.lossMeters}${high}(${leg.samples}/${leg.points} 个采样点)`);
  }
  for (const failure of result.failures) console.log(`- ${failure.legId ?? failure.file}:失败 — ${failure.reason}`);
  console.log(`海拔来自 ${result.provider}/${result.dataset}(约 ${result.resolutionMeters} m),共 ${result.requests} 次请求。`);
  console.log('注意:DEM 是地表高程,不是路面;隧道、桥梁、路堑会有偏差。');
}

export async function main(argv = process.argv.slice(2), deps = {}) {
  const options = parseArgs(argv);
  const result = await runElevation({ ...options, ...deps });
  if (options.json) console.log(JSON.stringify(result, null, 2));
  else printResult(result);
  return result.ok ? 0 : 1;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
  process.exitCode = await main();
}
