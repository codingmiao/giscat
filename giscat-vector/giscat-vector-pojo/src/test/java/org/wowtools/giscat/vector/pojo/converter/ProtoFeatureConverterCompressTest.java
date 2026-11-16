package org.wowtools.giscat.vector.pojo.converter;

import org.junit.Assert;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.io.WKTReader;
import org.wowtools.giscat.vector.pojo.Feature;
import org.wowtools.giscat.vector.pojo.FeatureCollection;
import org.wowtools.giscat.vector.pojo.util.SampleData;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 压缩输出{@link ProtoFeatureConverter#featureCollection2ProtoCompressed}测试
 * (参见 docs/giscat-compression-analysis 实测报告)
 *
 * @author liuyu
 */
public class ProtoFeatureConverterCompressTest {

    /**
     * 各压缩项开启后的round-trip：坐标按保留小数位舍入、属性不变
     */
    @org.junit.Test
    public void testRoundTripAllOptions() throws Exception {
        testRoundTrip("POINT (116.397457 39.908692)", 6);
        testRoundTrip("POINT (116.397457 39.908692)", 0);
        testRoundTrip("POINT (116.397457 39.908692)", 2);
        testRoundTrip("LINESTRING (30.123456 10.654321, 10.111111 30.222222, 40.333333 40.444444)", 6);
        testRoundTrip("POLYGON ((30.123456 10.654321, 40.111111 40.222222, 20.333333 40.444444, 10.555555 20.666666, 30.123456 10.654321))", 6);
        testRoundTrip("POLYGON ((10.123456 10.654321, 20.111111 10.222222, 20.333333 20.444444, 10.555555 20.666666, 10.123456 10.654321), (11.111111 11.222222, 12.333333 11.444444, 12.555555 12.666666, 11.111111 11.222222))", 6);
        testRoundTrip("MULTIPOINT ((10.123456 40.654321), (40.111111 30.222222), (20.333333 20.444444), (30.555555 10.666666))", 6);
        testRoundTrip("MULTILINESTRING ((10.123456 10.654321, 20.111111 20.222222, 10.333333 40.444444), (40.111111 40.222222, 30.333333 30.444444, 40.555555 20.666666, 30.777777 10.888888))", 6);
        testRoundTrip("MULTIPOLYGON (((30.123456 20.654321, 45.111111 40.222222, 10.333333 40.444444, 30.123456 20.654321)), ((15.111111 5.222222, 40.333333 10.444444, 10.555555 20.666666, 5.777777 10.888888, 15.111111 5.222222)))", 6);
        testRoundTrip("GEOMETRYCOLLECTION (POINT (40.123456 10.654321), LINESTRING (10.111111 10.222222, 20.333333 20.444444, 10.555555 40.666666), POLYGON ((40.123456 40.654321, 20.111111 45.222222, 45.333333 30.444444, 40.123456 40.654321)))", 6);
        testRoundTrip("GEOMETRYCOLLECTION (" +
                "POINT (40.123456 10.654321)," +
                "MULTIPOLYGON (((30.123456 20.654321, 45.111111 40.222222, 10.333333 40.444444, 30.123456 20.654321)))," +
                "GEOMETRYCOLLECTION (POINT (11.111111 22.222222))" +
                ")", 6);
    }

    private void testRoundTrip(String wkt, int precision) throws Exception {
        Geometry geometry = new WKTReader().read(wkt);
        //3d：z不量化，恒保留
        for (Coordinate coordinate : geometry.getCoordinates()) {
            coordinate.setZ(88.888);
        }
        FeatureCollection featureCollection = new FeatureCollection();
        featureCollection.setHeaders(Map.of("name", "测试", "list", List.of("s1", 1, true, Map.of("sub", "subValue"))));
        Feature feature = new Feature();
        feature.setGeometry(geometry);
        feature.setProperties(Map.of(
                "name", "hello",
                "id", 100,
                "subKey", Map.of("subK1", "sub1"),
                "listKey", List.of("a", "b", 3L, 4.5d)));
        featureCollection.setFeatures(new ArrayList<>(List.of(feature)));

        ProtoFeatureConverter.CompressOptions options = new ProtoFeatureConverter.CompressOptions()
                .frontCodingStringValues(true)
                .coordinatePrecision(precision)
                .deflate(true);
        byte[] compressed = ProtoFeatureConverter.featureCollection2ProtoCompressed(featureCollection, options);
        Assert.assertEquals((byte) 0x01, compressed[0]);//DEFLATE输出以魔数0x01开头
        FeatureCollection featureCollection1 = ProtoFeatureConverter.protoCompressed2featureCollection(compressed, SampleData.geometryFactory);

        //坐标校验：x/y应等于按precision舍入的期望值，z应原样保留
        Geometry geometry1 = featureCollection1.getFeatures().get(0).getGeometry();
        Coordinate[] coordinates = geometry.getCoordinates();
        Coordinate[] coordinates1 = geometry1.getCoordinates();
        Assert.assertEquals(coordinates.length, coordinates1.length);
        double scale = Math.pow(10, precision);
        for (int i = 0; i < coordinates.length; i++) {
            Assert.assertEquals(Math.round(coordinates[i].getX() * scale) / scale, coordinates1[i].getX(), 0);
            Assert.assertEquals(Math.round(coordinates[i].getY() * scale) / scale, coordinates1[i].getY(), 0);
            Assert.assertEquals(88.888, coordinates1[i].getZ(), 0);
        }
        //属性校验
        Map<String, Object> properties = feature.getProperties();
        Map<String, Object> properties1 = featureCollection1.getFeatures().get(0).getProperties();
        Assert.assertEquals(properties.size(), properties1.size());
        Assert.assertEquals("hello", properties1.get("name"));
        Assert.assertEquals(100, properties1.get("id"));
        Assert.assertEquals(Map.of("subK1", "sub1"), properties1.get("subKey"));
        Assert.assertEquals(List.of("a", "b", 3L, 4.5d), properties1.get("listKey"));
        Assert.assertEquals("测试", featureCollection1.getHeaders().get("name"));
    }

    /**
     * zstd压缩round-trip：各几何类型、各精度、z坐标保留、属性不变
     */
    @org.junit.Test
    public void testRoundTripZstd() throws Exception {
        testRoundTripZstd("POINT (116.397457 39.908692)", 6);
        testRoundTripZstd("POINT (116.397457 39.908692)", 0);
        testRoundTripZstd("LINESTRING (30.123456 10.654321, 10.111111 30.222222, 40.333333 40.444444)", 6);
        testRoundTripZstd("POLYGON ((30.123456 10.654321, 40.111111 40.222222, 20.333333 40.444444, 10.555555 20.666666, 30.123456 10.654321))", 6);
        testRoundTripZstd("MULTIPOINT ((10.123456 40.654321), (40.111111 30.222222))", 6);
        testRoundTripZstd("MULTILINESTRING ((10.123456 10.654321, 20.111111 20.222222), (40.111111 40.222222, 30.333333 30.444444))", 6);
        testRoundTripZstd("MULTIPOLYGON (((30.123456 20.654321, 45.111111 40.222222, 10.333333 40.444444, 30.123456 20.654321)))", 6);
        testRoundTripZstd("GEOMETRYCOLLECTION (POINT (40.123456 10.654321), LINESTRING (10.111111 10.222222, 20.333333 20.444444))", 6);
    }

    private void testRoundTripZstd(String wkt, int precision) throws Exception {
        Geometry geometry = new WKTReader().read(wkt);
        for (Coordinate coordinate : geometry.getCoordinates()) {
            coordinate.setZ(88.888);
        }
        FeatureCollection featureCollection = new FeatureCollection();
        featureCollection.setHeaders(Map.of("name", "测试"));
        Feature feature = new Feature();
        feature.setGeometry(geometry);
        feature.setProperties(Map.of("name", "hello", "id", 100));
        featureCollection.setFeatures(new ArrayList<>(List.of(feature)));

        ProtoFeatureConverter.CompressOptions options = new ProtoFeatureConverter.CompressOptions()
                .frontCodingStringValues(true)
                .coordinatePrecision(precision)
                .zstd(true);
        byte[] compressed = ProtoFeatureConverter.featureCollection2ProtoCompressed(featureCollection, options);
        Assert.assertEquals((byte) 0x02, compressed[0]);//zstd输出以魔数0x02开头
        FeatureCollection featureCollection1 = ProtoFeatureConverter.protoCompressed2featureCollection(compressed, SampleData.geometryFactory);

        Coordinate[] coordinates = geometry.getCoordinates();
        Coordinate[] coordinates1 = featureCollection1.getFeatures().get(0).getGeometry().getCoordinates();
        Assert.assertEquals(coordinates.length, coordinates1.length);
        double scale = Math.pow(10, precision);
        for (int i = 0; i < coordinates.length; i++) {
            Assert.assertEquals(Math.round(coordinates[i].getX() * scale) / scale, coordinates1[i].getX(), 0);
            Assert.assertEquals(Math.round(coordinates[i].getY() * scale) / scale, coordinates1[i].getY(), 0);
            Assert.assertEquals(88.888, coordinates1[i].getZ(), 0);
        }
        Assert.assertEquals("hello", featureCollection1.getFeatures().get(0).getProperties().get("name"));
        Assert.assertEquals("测试", featureCollection1.getHeaders().get("name"));
    }

    /**
     * zstd与deflate互斥：同时开启时zstd优先(输出0x02)
     */
    @org.junit.Test
    public void testZstdWinsOverDeflate() {
        FeatureCollection featureCollection = buildSampleCollection();
        byte[] compressed = ProtoFeatureConverter.featureCollection2ProtoCompressed(featureCollection,
                new ProtoFeatureConverter.CompressOptions().deflate(true).zstd(true));
        Assert.assertEquals((byte) 0x02, compressed[0]);
        FeatureCollection featureCollection1 = ProtoFeatureConverter.protoCompressed2featureCollection(compressed, SampleData.geometryFactory);
        Assert.assertEquals(1, featureCollection1.getFeatures().size());
    }

    /**
     * 未开启任何压缩项时输出应与{@link ProtoFeatureConverter#featureCollection2Proto}一致
     */
    @org.junit.Test
    public void testNoOptionEqualsPlain() {
        FeatureCollection featureCollection = buildSampleCollection();
        byte[] plain = ProtoFeatureConverter.featureCollection2Proto(featureCollection);
        byte[] compressed = ProtoFeatureConverter.featureCollection2ProtoCompressed(featureCollection,
                new ProtoFeatureConverter.CompressOptions());
        Assert.assertArrayEquals(plain, compressed);
        //裸proto也能被protoCompressed2featureCollection解析
        FeatureCollection featureCollection1 = ProtoFeatureConverter.protoCompressed2featureCollection(plain, SampleData.geometryFactory);
        Assert.assertEquals(1, featureCollection1.getFeatures().size());
    }

    /**
     * 老方法featureCollection2Proto/proto2featureCollection不受影响，且老方法可解码量化输出的未压缩形式
     */
    @org.junit.Test
    public void testPlainDecodeCompat() throws Exception {
        FeatureCollection featureCollection = buildSampleCollection();
        byte[] plain = ProtoFeatureConverter.featureCollection2Proto(featureCollection);
        FeatureCollection featureCollection1 = ProtoFeatureConverter.proto2featureCollection(plain, SampleData.geometryFactory);
        Assert.assertTrue(featureCollection.getFeatures().get(0).getGeometry()
                .equalsNorm(featureCollection1.getFeatures().get(0).getGeometry()));

        //仅量化、不deflate：老方法proto2featureCollection也能解(新增proto字段向后兼容)
        byte[] quantized = ProtoFeatureConverter.featureCollection2ProtoCompressed(featureCollection,
                new ProtoFeatureConverter.CompressOptions().coordinatePrecision(6));
        FeatureCollection featureCollection2 = ProtoFeatureConverter.proto2featureCollection(quantized, SampleData.geometryFactory);
        Assert.assertTrue(featureCollection1.getFeatures().get(0).getGeometry()
                .equalsNorm(featureCollection2.getFeatures().get(0).getGeometry()));
        //新方法也能解
        FeatureCollection featureCollection3 = ProtoFeatureConverter.protoCompressed2featureCollection(quantized, SampleData.geometryFactory);
        Assert.assertTrue(featureCollection1.getFeatures().get(0).getGeometry()
                .equalsNorm(featureCollection3.getFeatures().get(0).getGeometry()));
    }

    /**
     * 量化值超出int32范围时应抛出明确异常
     */
    @org.junit.Test
    public void testPrecisionOverflow() {
        FeatureCollection featureCollection = new FeatureCollection();
        Feature feature = new Feature();
        feature.setGeometry(SampleData.geometryFactory.createPoint(new Coordinate(116.397457, 39.908692)));
        feature.setProperties(Map.of("k", "v"));
        featureCollection.setFeatures(new ArrayList<>(List.of(feature)));
        try {
            ProtoFeatureConverter.featureCollection2ProtoCompressed(featureCollection,
                    new ProtoFeatureConverter.CompressOptions().coordinatePrecision(9));
            Assert.fail("应抛出IllegalArgumentException");
        } catch (IllegalArgumentException e) {
            //expected 116.397457*1e9 > Integer.MAX_VALUE
        }
    }

    /**
     * 体积：各压缩项应有单调收益(在字符串重复较多的数据上)
     */
    @org.junit.Test
    public void testSizeReduction() {
        //构造字符串重复较多的数据
        ArrayList<Feature> features = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            Feature feature = new Feature();
            feature.setGeometry(SampleData.geometryFactory.createPoint(new Coordinate(116.0 + i * 0.001, 39.9 + i * 0.001)));
            feature.setProperties(Map.of(
                    "buro", "局编码" + (i % 20),
                    "type", "发电机车",
                    "itemName", "物资AB-" + (10000 + i),
                    "num", i));
            features.add(feature);
        }
        FeatureCollection featureCollection = new FeatureCollection();
        featureCollection.setFeatures(features);

        int plain = ProtoFeatureConverter.featureCollection2Proto(featureCollection).length;
        int sorted = ProtoFeatureConverter.featureCollection2ProtoCompressed(featureCollection,
                new ProtoFeatureConverter.CompressOptions().sortStringValues(true)).length;
        int frontCoded = ProtoFeatureConverter.featureCollection2ProtoCompressed(featureCollection,
                new ProtoFeatureConverter.CompressOptions().frontCodingStringValues(true)).length;
        int quantized = ProtoFeatureConverter.featureCollection2ProtoCompressed(featureCollection,
                new ProtoFeatureConverter.CompressOptions().coordinatePrecision(6)).length;
        int all = ProtoFeatureConverter.featureCollection2ProtoCompressed(featureCollection,
                new ProtoFeatureConverter.CompressOptions().frontCodingStringValues(true).coordinatePrecision(6).deflate(true)).length;
        int allZstd = ProtoFeatureConverter.featureCollection2ProtoCompressed(featureCollection,
                new ProtoFeatureConverter.CompressOptions().frontCodingStringValues(true).coordinatePrecision(6).zstd(true)).length;

        System.out.println("plain proto:    " + plain);
        System.out.println("+sortStrings:   " + sorted);
        System.out.println("+frontCoding:   " + frontCoded);
        System.out.println("+quantize(6):   " + quantized);
        System.out.println("+all+deflate:   " + all);
        System.out.println("+all+zstd:      " + allZstd);
        Assert.assertTrue(sorted <= plain);
        Assert.assertTrue(frontCoded < plain);
        Assert.assertTrue(quantized < plain);
        Assert.assertTrue(all < plain / 2);
        //zstd同级别下应不劣于deflate
        Assert.assertTrue(allZstd <= all);
    }

    private static FeatureCollection buildSampleCollection() {
        FeatureCollection featureCollection = new FeatureCollection();
        featureCollection.setHeaders(Map.of("frame", "test"));
        Feature feature = new Feature();
        feature.setGeometry(SampleData.point);
        feature.setProperties(Map.of("name", "hello", "id", 1));
        featureCollection.setFeatures(new ArrayList<>(List.of(feature)));
        return featureCollection;
    }
}
