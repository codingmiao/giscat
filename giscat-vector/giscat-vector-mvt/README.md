# giscat-vector-mvt

[Mapbox Vector Tile (MVT)](https://github.com/mapbox/vector-tile-spec) 的生成与解析工具：把 giscat 的 `Feature` 构建为 MVT 瓦片字节，或把 MVT 字节解析回 `Feature`。

[基于 springboot 编写矢量瓦片服务示例](https://blog.wowtools.org/2022/04/28/2022-04-28-mapbox-gl-tutorial-8/)

# install

```xml
<dependency>
    <groupId>org.wowtools</groupId>
    <artifactId>giscat-vector-mvt</artifactId>
    <version>g1.7.4</version>
</dependency>
```

# 生成 MVT

```java
GeometryFactory gf = new GeometryFactory();
byte z = 12;
int x = 3223, y = 1774;
MvtBuilder mvtBuilder = new MvtBuilder(z, x, y, gf);
MvtLayer mvtLayer = mvtBuilder.getOrCreateLayer("testLayer");
mvtLayer.addFeature(new Feature(
        gf.createPoint(new Coordinate(103.31, 23.35)),
        Map.of("name", "233")
));
byte[] bytes = mvtBuilder.toBytes();
```

`MvtBuilder` 构造参数：

| 参数 | 说明 |
|---|---|
| `z` (byte) | 缩放级别 |
| `x`/`y` (int) | 瓦片行列号 |
| `extent` | 瓦片像素范围，默认 4096（MVT 规范推荐值） |
| `clipBuffer` | 裁剪缓冲（像素），默认 8，0 = 严格在瓦片边界裁剪 |
| `geometryFactory` | jts GeometryFactory |

`MvtLayer` 方法：

- `addFeature(Feature)`：先裁剪（`TileClip`）再编码
- `addClipedFeature(Feature)`：已裁剪好的 feature，性能更好
- `addFeatures` / `addClipedFeatures`：批量版本
- 构造时的 `simplifyDistance`（单位瓦片像素，0 不简化）控制几何简化

# 解析 MVT

```java
// 解析为瓦片坐标系(像素)下的Feature
MvtParser.MvtFeatureLayer[] layers = MvtParser.parse2TileCoords(bytes, gf);
// 解析并转换为wgs84经纬度坐标
MvtParser.MvtFeatureLayer[] layers2 = MvtParser.parse2Wgs84Coords(z, x, y, bytes, gf);

for (MvtParser.MvtFeatureLayer layer : layers2) {
    System.out.println(layer.getLayerName());
    for (Feature feature : layer.getFeatures()) {
        System.out.println(feature.getGeometry());
        System.out.println(feature.getProperties());
    }
}
```

# 坐标转换（`MvtCoordinateConvertor`）

单个瓦片内 WGS84 经纬度 ↔ MVT 像素坐标互转：

```java
MvtCoordinateConvertor convertor = new MvtCoordinateConvertor(z, x, y);
int mvtX = convertor.wgs84X2mvt(103.31);
double lon = convertor.mvtX2wgs84(mvtX);
```

# 说明

- 属性值类型映射：String→string_value、Integer/Long→sint_value、Float→float_value、Double→double_value、Boolean→bool_value、其他→`toString()` 的 string_value
- 多边形环方向：地理坐标下外环强制 CCW、内环强制 CW（编码后在瓦片 Y 向下坐标系中符合 MVT 规范）
- `VectorTile` 是 protobuf 编译器生成的 MVT 规范消息类（勿手改）

完整的示例请参阅[测试用例](src/test/java)
