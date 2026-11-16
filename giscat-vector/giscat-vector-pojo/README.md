# giscat-vector-pojo

基于 [jts](https://locationtech.io/) 的基础 GIS 对象定义（Feature / FeatureCollection / Geometry），及其与 GeoJSON、ProtoFeature（protobuf 二进制）的互转。

ProtoFeature 是一套比 wkb、geojson 压缩率更高的二进制序列化规范，详见 [ProtoFeature.proto](src/main/resources/ProtoFeature.proto)。

# install

```xml
<dependency>
    <groupId>org.wowtools</groupId>
    <artifactId>giscat-vector-pojo</artifactId>
    <version>g1.7.4</version>
</dependency>
```

# 对象模型

- `Feature`：`Geometry geometry` + `Map<String, Object> properties`，properties 支持嵌套 map/list
- `FeatureCollection`：`List<Feature> features` + `Map<String, Object> headers`（头信息，可放任意描述性数据）
- `PojoConstant.geometryFactory`：通用 `GeometryFactory` 常量

# 与 geojson 互转

```java
// geojson -> FeatureCollection
GeometryFactory geometryFactory = new GeometryFactory();
FeatureCollection featureCollection =
        GeoJsonFeatureConverter.fromGeoJsonFeatureCollection(strGeoJson, geometryFactory);
for (Feature feature : featureCollection.getFeatures()) {
    System.out.println(feature.getGeometry());      // POINT (30 10)
    System.out.println(feature.getProperties());    // {name=hello ...}
}

// FeatureCollection -> geojson
GeoJsonObject.FeatureCollection geoJson = GeoJsonFeatureConverter.toGeoJson(featureCollection);
System.out.println(geoJson.toGeoJsonString());
```

`GeoJsonObject` 是 geojson 的 pojo 表示（`Point`/`LineString`/`Polygon`/`Multi*`/`GeometryCollection`/`Feature`/`FeatureCollection`），可单独使用。

完整的示例请参阅[测试用例](src/test/java/org/wowtools/giscat/vector/pojo/converter/GeoJsonFeatureConverterTest.java)

与 [bjornharrtell/jts2geojson](https://github.com/bjornharrtell/jts2geojson) 的性能比对
![与bjornharrtell的geojson的性能比对](doc/imgs/geojson_vs.jpg)

| ~ |反序列化 |序列化 |
|--|--|--|
|bjornharrtell |52998.875 ± 14695.850 |3284.615 ± 983.774 |
|giscat |33918.695 ± 4993.636 |2875.404 ± 242.143 |

[JMH测试代码](src/test/java/org/wowtools/giscat/vector/pojo/converter/GeoJsonFeatureConverterJmhTest.java)

# 与 wkb 互转

geometry 对象使用了 jts Geometry，与 wkb 互转可直接参考 [jts 的示例](https://github.com/locationtech/jts/blob/master/modules/core/src/test/java/org/locationtech/jts/io/WKTReadWriteTest.java)

# 与 protobuf 互转

## 基本转换

```java
// FeatureCollection -> ProtoFeature bytes
FeatureCollection featureCollection = new FeatureCollection();
ArrayList<Feature> features = new ArrayList<>(2);
for (int i = 0; i < 2; i++) {
    Feature feature = new Feature();
    feature.setGeometry(new WKTReader().read("POINT (30 10)"));
    feature.setProperties(Map.of("id", 1, "name", "tom"));
    features.add(feature);
}
featureCollection.setFeatures(features);
byte[] bytes = ProtoFeatureConverter.featureCollection2Proto(featureCollection);

// ProtoFeature bytes -> FeatureCollection
FeatureCollection featureCollection1 = ProtoFeatureConverter.proto2featureCollection(bytes, SampleData.geometryFactory);
for (Feature feature : featureCollection1.getFeatures()) {
    System.out.println(feature.getGeometry());      // jts geometry
    System.out.println(feature.getProperties());   // Map<String, Object>
}

// 单个 Geometry 的互转
byte[] geometryBytes = ProtoFeatureConverter.geometry2Proto(geometry);
Geometry geometry1 = ProtoFeatureConverter.proto2Geometry(geometryBytes, SampleData.geometryFactory);
```

完整的示例请参阅[测试用例](src/test/java/org/wowtools/giscat/vector/pojo/converter/ProtoFeatureConverterTest.java)

## 压缩输出

`ProtoFeatureConverter.featureCollection2ProtoCompressed(fc, options)` 支持按 `CompressOptions` 开启各压缩项，
解码统一走 `protoCompressed2featureCollection(bytes, geometryFactory)`（自动识别压缩格式，也兼容未压缩的普通输出）。

```java
byte[] compressed = ProtoFeatureConverter.featureCollection2ProtoCompressed(featureCollection,
        new ProtoFeatureConverter.CompressOptions()
                .frontCodingStringValues(true)   // 字符串front-coding
                .coordinatePrecision(6)          // 坐标量化：保留6位小数(≈0.1m)
                .zstd(true));                     // 整体zstd压缩(默认lv19)
FeatureCollection fc = ProtoFeatureConverter.protoCompressed2featureCollection(compressed, geometryFactory);
```

各压缩项（默认全部关闭，按需开启）：

| 选项 | 说明 | 实测收益 |
|---|---|---|
| `frontCodingStringValues(true)` | 属性字符串字典序排序 + front-coding（只存公共前缀长度+后缀），隐含排序 | 字符串部分 -64.3% |
| `coordinatePrecision(n)` | 几何 x/y 坐标量化为 int32（`round(坐标×10^n)`），**有损**，按自己的精度需求选 n，如 6 位≈0.1m；z 坐标不量化 | 几何部分 -44.9% |
| `zstd(true)` / `zstdLevel(n)` | 整体 zstd 压缩（1-22 级，默认 19），输出 `[0x02]+zstd frame` | 同级别比 DEFLATE 再省约 23% |
| `deflate(true)` | 整体 DEFLATE 压缩，输出 `[0x01]+zlib`；与 zstd 互斥，同时开启时 zstd 优先 | 整体 -79.3% |
| `sortStringValues(true)` | 仅排序字符串（front-coding 的弱化版，单独用收益很小，一般直接用 front-coding） | ~1% |

真实数据（266,684 B 原始 pbf）全开后的实测体积：

| 方案 | 体积 |
|---|---|
| 仅 deflate | 45,714 B |
| 全开 + zstd lv19 | **35,165 B（-86.8%）** |

注意：

- 量化与 front-coding 依赖新增的 proto 字段（`qx/qy`、`coordinatePrecision`、`frontCodedStringValues`），
  消费端若是旧版解码器（不识别新字段）会读不到坐标/丢失字符串，需消费端同步升级；
- 量化值超出 int32 范围时抛 `IllegalArgumentException`（提示降低精度）；
- 未开启任何压缩项时，输出与 `featureCollection2Proto` 完全一致。

# 其它

`FoolStyleFeatureConverter`：从 list/array/字符串等"笨拙"格式快速构造 jts 几何的便捷方法集
（`xy2Point`、`list2Line`、`str2Polygon` 等），详见类内 javadoc。
