// 坐标系与距离:高德返回的 GCJ-02 与公开 DEM / GPX 用的 WGS84 之间换算,以及球面距离。
//
// GCJ-02 的偏移算法是公开的;正向(WGS84 → GCJ-02)直接套公式,逆向(GCJ-02 → WGS84)
// 用迭代逼近,三次就够(残差 < 1e-7 度,约厘米级)。境外坐标不做偏移。

const A = 6378245.0;
const EE = 0.00669342162296594323;
const PI = Math.PI;

/** 中国范围外不偏移。取的是常见实现的包络,不是国界。 */
export function outOfChina(lat, lon) {
  return lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271;
}

function transformLat(x, y) {
  let ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
  ret += ((20.0 * Math.sin(6.0 * x * PI) + 20.0 * Math.sin(2.0 * x * PI)) * 2.0) / 3.0;
  ret += ((20.0 * Math.sin(y * PI) + 40.0 * Math.sin((y / 3.0) * PI)) * 2.0) / 3.0;
  ret += ((160.0 * Math.sin((y / 12.0) * PI) + 320 * Math.sin((y * PI) / 30.0)) * 2.0) / 3.0;
  return ret;
}

function transformLon(x, y) {
  let ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
  ret += ((20.0 * Math.sin(6.0 * x * PI) + 20.0 * Math.sin(2.0 * x * PI)) * 2.0) / 3.0;
  ret += ((20.0 * Math.sin(x * PI) + 40.0 * Math.sin((x / 3.0) * PI)) * 2.0) / 3.0;
  ret += ((150.0 * Math.sin((x / 12.0) * PI) + 300.0 * Math.sin((x / 30.0) * PI)) * 2.0) / 3.0;
  return ret;
}

function delta(lat, lon) {
  let dLat = transformLat(lon - 105.0, lat - 35.0);
  let dLon = transformLon(lon - 105.0, lat - 35.0);
  const radLat = (lat / 180.0) * PI;
  let magic = Math.sin(radLat);
  magic = 1 - EE * magic * magic;
  const sqrtMagic = Math.sqrt(magic);
  dLat = (dLat * 180.0) / (((A * (1 - EE)) / (magic * sqrtMagic)) * PI);
  dLon = (dLon * 180.0) / ((A / sqrtMagic) * Math.cos(radLat) * PI);
  return { dLat, dLon };
}

/** WGS84 → GCJ-02。境外原样返回。 */
export function wgs84ToGcj02(lat, lon) {
  if (outOfChina(lat, lon)) return { lat, lon };
  const { dLat, dLon } = delta(lat, lon);
  return { lat: lat + dLat, lon: lon + dLon };
}

/** GCJ-02 → WGS84。境外原样返回;迭代逼近,默认三次。 */
export function gcj02ToWgs84(lat, lon, iterations = 3) {
  if (outOfChina(lat, lon)) return { lat, lon };
  let wLat = lat;
  let wLon = lon;
  for (let i = 0; i < iterations; i += 1) {
    const g = wgs84ToGcj02(wLat, wLon);
    wLat += lat - g.lat;
    wLon += lon - g.lon;
  }
  return { lat: wLat, lon: wLon };
}

/** 两个坐标之间的球面距离(公里)。 */
export function haversineKm(a, b) {
  const rad = PI / 180;
  const dLat = (b.lat - a.lat) * rad;
  const dLon = (b.lon - a.lon) * rad;
  const h = Math.sin(dLat / 2) ** 2 + Math.cos(a.lat * rad) * Math.cos(b.lat * rad) * Math.sin(dLon / 2) ** 2;
  return 2 * 6371 * Math.asin(Math.min(1, Math.sqrt(h)));
}
