# giscat-vector-util

一系列处理矢量数据的工具：坐标转换（经纬度/瓦片/UTM/Web墨卡托互转）、bbox 分析、瓦片内快速裁剪。

# install

```xml
<dependency>
    <groupId>org.wowtools</groupId>
    <artifactId>giscat-vector-util</artifactId>
    <version>g1.7.4</version>
</dependency>
```

# 坐标转换（cst 包）

## 经纬度 ↔ 瓦片 index（`Tile2Wgs84`）

Web Mercator 瓦片方案（XYZ/OSM 瓦片），`z` 为 `byte`：

```java
// 瓦片左上角经纬度
double lon = Tile2Wgs84.tileX2lon(x, z);
double lat = Tile2Wgs84.tileY2lat(y, z);
// 经纬度→瓦片：整数部分是瓦片列/行号，小数部分是该点在瓦片内从左/从上开始的百分比位置
double tileX = Tile2Wgs84.lon2tileX(lon, z);
double tileY = Tile2Wgs84.lat2tileY(lat, z);
```

## 经纬度 ↔ Web 墨卡托（`WebMercator2Wgs84`）

EPSG:3857，墨卡托单位米：

```java
double mercatorX = WebMercator2Wgs84.lon2WebMercatorX(lon);
double mercatorY = WebMercator2Wgs84.lat2WebMercatorY(lat);
double lon1 = WebMercator2Wgs84.webMercatorX2lon(mercatorX);
double lat1 = WebMercator2Wgs84.webMercatorY2lat(mercatorY);
```

## 经纬度 ↔ UTM（`Utm2Wgs84`）

UTM zone 由 `byte zone`（1-60 经度带号）+ `char letter`（纬度带号 C-X，无 I/O）表示：

```java
// 字符串形式支持 "18 G 615471.66 4789269.78" 或 "18G 615471.66 4789269.78"
LonLat lonlat = Utm2Wgs84.utm2wgs84("18 G 615471.66 4789269.78");
// 经纬度→UTM（自动计算zone/letter，easting/northing单位米）
Utm2Wgs84.UtmCoord utm = Utm2Wgs84.wgs842utm(-73.48, -47.04);
```

`LonLat` 是经纬度值对象，注意构造器参数顺序为 `(longitude, latitude)`。

# 分析（analyse 包）

## Bbox（`Bbox`）

geometry 包围盒及基于 bbox 的空间相交判断：

```java
Bbox bbox = new Bbox(geometry);          // 取JTS envelope构造
boolean b1 = bbox.intersects(otherBbox); // 与另一个Bbox是否相交
boolean b2 = bbox.envIntersects(geo);    // 与geometry的envelope是否相交
boolean b3 = bbox.intersects(x, y);      // 点是否在bbox内
Polygon polygon = bbox.toPolygon(geometryFactory);
```

## TileClip（`TileClip`）

高效的瓦片内数据裁剪器，用于提高矢量瓦片生成性能——对线类型做了自研快速裁剪，比 JTS `intersection` 快几个数量级
（JMH：jts 约 132ms/op vs tileClip 约 0.26ms/op）：

```java
TileClip tileClip = new TileClip(xmin, ymin, xmax, ymax, geometryFactory);
Geometry clipped = tileClip.intersection(geometry); // 完全在窗口外返回null
```

- Point：在窗口内返回该点，否则 null
- LineString/MultiLineString：自研快速裁剪
- 其他类型（Polygon 等）：退化为 JTS `intersection`

# 完整示例

详见[测试用例](src/test/java)
