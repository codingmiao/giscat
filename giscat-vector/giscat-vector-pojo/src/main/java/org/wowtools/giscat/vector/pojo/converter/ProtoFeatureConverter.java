/*****************************************************************
 *  Copyright (c) 2022- "giscat by 刘雨 (https://github.com/codingmiao/giscat)"
 *  Licensed to the Apache Software Foundation (ASF) under one
 *  or more contributor license agreements.  See the NOTICE file
 *  distributed with this work for additional information
 *  regarding copyright ownership.  The ASF licenses this file
 *  to you under the Apache License, Version 2.0 (the
 *  "License"); you may not use this file except in compliance
 *  with the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing,
 *  software distributed under the License is distributed on an
 *  "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 *  KIND, either express or implied.  See the License for the
 *  specific language governing permissions and limitations
 *  under the License.
 ****************************************************************/
package org.wowtools.giscat.vector.pojo.converter;

import com.github.luben.zstd.Zstd;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors;
import com.google.protobuf.InvalidProtocolBufferException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.locationtech.jts.geom.*;
import org.wowtools.giscat.vector.pojo.Feature;
import org.wowtools.giscat.vector.pojo.FeatureCollection;
import org.wowtools.giscat.vector.pojo.proto.ProtoFeature;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * ProtoFeature bytes与Feature的相互转换
 *
 * @author liuyu
 * @date 2022/3/25
 */
public class ProtoFeatureConverter {
    // List.indexes 标注list中的第n个元素的类型是什么类型，如[1L,2D,'SSS'] 的indexes为 [5,2,7]
    private static final int doubleValueIdsIndex = 2;
    private static final int floatValueIdsIndex = 3;
    private static final int sint32ValueIdsIndex = 4;
    private static final int sint64ValueIdsIndex = 5;
    private static final int boolValuesIndex = 6;
    private static final int stringValueIdsIndex = 7;
    private static final int bytesValueIdsIndex = 8;
    private static final int mapValuesIndex = 9;
    private static final int subListValuesIndex = 10;

    private static final ProtoFeature.NullGeometry nullGeometry = ProtoFeature.NullGeometry.getDefaultInstance();
    private static final ProtoFeature.Map nullMap = ProtoFeature.Map.newBuilder().build();

    /**
     * 压缩输出的魔数首字节。合法的FeatureCollection proto首字节只会是字段tag(0x0A-0x52)，不会是0x01/0x02，
     * 因此可以无歧义地与普通proto输出区分开
     */
    private static final byte COMPRESSED_MAGIC = 0x01;
    private static final byte ZSTD_MAGIC = 0x02;

    /**
     * FeatureCollection压缩输出选项，参见 docs/giscat-compression-analysis 实测报告中的三个最大收益项：
     * <ol>
     *     <li>{@link #deflate} 整体DEFLATE压缩，实测-79.3%，是最大杠杆；</li>
     *     <li>{@link #frontCodingStringValues} stringValues字典序排序+front-coding，实测字符串部分-64.3%，
     *     排序后相邻字符串共享前缀、只存(公共前缀长度,后缀)；</li>
     *     <li>{@link #coordinatePrecision} 几何坐标量化(保留小数点后N位)，实测几何部分-44.9%。量化后x/y以int存储、
     *     精度声明在FeatureCollection.coordinatePrecision上，z不量化。按自己的精度需求选择，如6位小数≈0.1m。</li>
     *     <li>{@link #zstd} 整体zstd压缩，同级别下比DEFLATE再省约23%(真实数据实测lv19: 35,164B vs DEFLATE 45,714B)，
     *     与{@link #deflate}互斥，同时开启时zstd优先。</li>
     * </ol>
     * 各项默认全部关闭，按需开启。注意：量化与front-coding依赖新增的proto字段，
     * 若消费端是旧版解码器(不识别新字段)，坐标将读不到、字符串会丢失，需消费端同步升级。
     */
    public static final class CompressOptions {
        private boolean sortStringValues = false;
        private boolean frontCodingStringValues = false;
        private int coordinatePrecision = -1;
        private boolean deflate = false;
        private boolean zstd = false;
        private int zstdLevel = 19;

        /**
         * stringValues字典序排序。排序本身对解码端透明；但单独排序的实测收益很小(~1%)，
         * 通常应改用{@link #frontCodingStringValues}
         */
        public CompressOptions sortStringValues(boolean sortStringValues) {
            this.sortStringValues = sortStringValues;
            return this;
        }

        /**
         * stringValues字典序排序 + front-coding(报告建议1，实测字符串部分-64.3%)：
         * 排序后每个字符串存(与前一字符串的公共前缀长度,后缀)，编码到FeatureCollection.frontCodedStringValues，
         * 解码端将其还原为等价的stringValues，对上层透明。隐含排序，无需再设置sortStringValues
         */
        public CompressOptions frontCodingStringValues(boolean frontCodingStringValues) {
            this.frontCodingStringValues = frontCodingStringValues;
            return this;
        }

        /**
         * 几何坐标量化：保留小数点后coordinatePrecision位(报告建议2，实测几何部分-44.9%)。
         * 传入小于0的值表示不量化。
         *
         * @param coordinatePrecision 保留小数点后的位数，如6(≈0.1m精度)；实际坐标 = 量化值/10^coordinatePrecision
         */
        public CompressOptions coordinatePrecision(int coordinatePrecision) {
            this.coordinatePrecision = coordinatePrecision;
            return this;
        }

        /**
         * 整体DEFLATE压缩(报告建议3，实测-79.3%)，输出格式为 [0x01] + zlib(proto bytes)。
         * 与{@link #zstd(boolean)}互斥，同时开启时zstd优先
         */
        public CompressOptions deflate(boolean deflate) {
            this.deflate = deflate;
            return this;
        }

        /**
         * 整体zstd压缩，输出格式为 [0x02] + zstd frame(proto bytes)。
         * 同级别下比DEFLATE再省约23%(真实数据实测lv19: 35,164B vs DEFLATE 45,714B)，
         * 且压缩速度更快(lv19约77ms/218KB输入)。默认级别19，可用{@link #zstdLevel(int)}调整
         */
        public CompressOptions zstd(boolean zstd) {
            this.zstd = zstd;
            return this;
        }

        /**
         * zstd压缩级别(1-22，默认19)。级别越高体积越小、耗时越长：
         * 实测lv3≈12ms/44,123B、lv9≈3ms/41,221B、lv19≈77ms/35,164B(218KB输入)
         */
        public CompressOptions zstdLevel(int zstdLevel) {
            this.zstdLevel = zstdLevel;
            return this;
        }

        public boolean isSortStringValues() {
            return sortStringValues;
        }

        public boolean isFrontCodingStringValues() {
            return frontCodingStringValues;
        }

        public int getCoordinatePrecision() {
            return coordinatePrecision;
        }

        public boolean isDeflate() {
            return deflate;
        }

        public boolean isZstd() {
            return zstd;
        }

        public int getZstdLevel() {
            return zstdLevel;
        }
    }

    /**
     * FeatureCollection 转 压缩ProtoFeature bytes，可按{@link CompressOptions}开启各压缩项。
     * 未开启任何压缩项时输出与{@link #featureCollection2Proto}一致。
     *
     * @param featureCollection FeatureCollection
     * @param options           压缩选项
     * @return ProtoFeature bytes
     */
    public static byte[] featureCollection2ProtoCompressed(@NotNull FeatureCollection featureCollection, @NotNull CompressOptions options) {
        ToProtoKeyValueCell keyValueCell = new ToProtoKeyValueCell();
        if (options.sortStringValues || options.frontCodingStringValues) {
            //预收集所有字符串值并排序，预填stringValues索引，后续getId自然按有序id分配(对解码透明)
            TreeSet<String> strings = new TreeSet<>();
            if (null != featureCollection.getHeaders()) {
                collectStrings(featureCollection.getHeaders(), strings);
            }
            if (null != featureCollection.getFeatures()) {
                for (Feature feature : featureCollection.getFeatures()) {
                    if (null != feature.getProperties()) {
                        collectStrings(feature.getProperties(), strings);
                    }
                }
            }
            keyValueCell.stringValues.preSeed(strings);
        }
        CoordinateQuantizer quantizer = null;
        if (options.coordinatePrecision >= 0) {
            quantizer = new CoordinateQuantizer(options.coordinatePrecision);
        }
        byte[] protoBytes = featureCollection2ProtoBytes(featureCollection, keyValueCell, quantizer, options.frontCodingStringValues);
        if (options.zstd) {
            //zstd与deflate互斥，zstd优先
            ByteArrayOutputStream bos = new ByteArrayOutputStream(protoBytes.length / 2 + 16);
            bos.write(ZSTD_MAGIC);
            byte[] compressed = zstdCompress(protoBytes, options.zstdLevel);
            bos.write(compressed, 0, compressed.length);
            return bos.toByteArray();
        }
        if (options.deflate) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(protoBytes.length / 2 + 16);
            bos.write(COMPRESSED_MAGIC);
            byte[] deflated = deflate(protoBytes);
            bos.write(deflated, 0, deflated.length);
            return bos.toByteArray();
        }
        return protoBytes;
    }

    /**
     * 压缩ProtoFeature bytes 转 FeatureCollection，兼容四种输入：
     * {@link #featureCollection2ProtoCompressed}的DEFLATE输出(0x01开头，自动解压)、
     * 其zstd输出(0x02开头，自动解压)、
     * 其未开启压缩的量化输出、以及{@link #featureCollection2Proto}的普通输出。
     *
     * @param bytes           ProtoFeature bytes
     * @param geometryFactory jts GeometryFactory
     * @return FeatureCollection
     */
    public static @NotNull FeatureCollection protoCompressed2featureCollection(byte[] bytes, @NotNull GeometryFactory geometryFactory) {
        if (null != bytes && bytes.length > 0) {
            if (bytes[0] == COMPRESSED_MAGIC) {
                bytes = inflate(bytes, 1, bytes.length - 1);
            } else if (bytes[0] == ZSTD_MAGIC) {
                bytes = zstdDecompress(bytes, 1, bytes.length - 1);
            }
        }
        return proto2featureCollection(bytes, geometryFactory);
    }

    /**
     * 递归收集properties中的所有字符串值(含嵌套map/list)，与转换时收集到stringValues的内容一致
     */
    private static void collectStrings(Object v, Set<String> out) {
        if (null == v) {
            return;
        }
        if (v instanceof String) {
            out.add((String) v);
        } else if (v instanceof Map) {
            for (Object x : ((Map<?, ?>) v).values()) {
                collectStrings(x, out);
            }
        } else if (v instanceof List) {
            for (Object x : (List<?>) v) {
                collectStrings(x, out);
            }
        }
    }

    private static byte[] deflate(byte[] in) {
        Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION);
        try {
            deflater.setInput(in);
            deflater.finish();
            ByteArrayOutputStream bos = new ByteArrayOutputStream(in.length / 2 + 16);
            byte[] buf = new byte[8192];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static byte[] inflate(byte[] in, int offset, int length) {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(in, offset, length);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(length * 4 + 64);
            byte[] buf = new byte[8192];
            while (!inflater.finished()) {
                int n = inflater.inflate(buf);
                if (0 == n && inflater.needsInput()) {
                    throw new RuntimeException("压缩数据不完整");
                }
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (DataFormatException e) {
            throw new RuntimeException("非法的压缩数据", e);
        } finally {
            inflater.end();
        }
    }

    private static byte[] zstdCompress(byte[] in, int level) {
        return Zstd.compress(in, level);
    }

    private static byte[] zstdDecompress(byte[] in, int offset, int length) {
        long expectedSize = Zstd.getFrameContentSize(in, offset, length);
        if (expectedSize <= 0) {
            //非zstd frame(如截断/损坏数据)，getFrameContentSize返回-1
            throw new RuntimeException("非法的zstd压缩数据");
        }
        //zstd-jni的ByteBuffer重载要求direct buffer，这里直接走byte[]重载(先拷出slice)
        byte[] slice = Arrays.copyOfRange(in, offset, offset + length);
        return Zstd.decompress(slice, (int) expectedSize);
    }

    /**
     * front-coding编码：字符串需已字典序排序，每个字符串编码为
     * varint(与前一字符串的公共前缀字符数) + varint(后缀字节数) + 后缀UTF-8字节
     */
    private static byte[] frontCode(@NotNull List<String> sortedStrings) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        String prev = "";
        for (String s : sortedStrings) {
            int common = 0;
            int max = Math.min(prev.length(), s.length());
            while (common < max && prev.charAt(common) == s.charAt(common)) {
                common++;
            }
            byte[] suffixBytes = s.substring(common).getBytes(StandardCharsets.UTF_8);
            writeVarint(bos, common);
            writeVarint(bos, suffixBytes.length);
            bos.write(suffixBytes, 0, suffixBytes.length);
            prev = s;
        }
        return bos.toByteArray();
    }

    private static void writeVarint(@NotNull ByteArrayOutputStream bos, int v) {
        while ((v & ~0x7F) != 0) {
            bos.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        bos.write(v);
    }

    /**
     * front-coding解码，还原出排序的字符串列表(第i个即stringValueId为i的字符串)
     */
    private static @NotNull List<String> frontDecode(byte @NotNull [] bytes) {
        ArrayList<String> res = new ArrayList<>();
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        String prev = "";
        while (buf.hasRemaining()) {
            int common = readVarint(buf);
            int suffixLen = readVarint(buf);
            byte[] suffixBytes = new byte[suffixLen];
            buf.get(suffixBytes);
            String s = prev.substring(0, common) + new String(suffixBytes, StandardCharsets.UTF_8);
            res.add(s);
            prev = s;
        }
        return res;
    }

    private static int readVarint(@NotNull ByteBuffer buf) {
        int v = 0;
        int shift = 0;
        while (true) {
            if (!buf.hasRemaining()) {
                throw new RuntimeException("非法的front-coding数据：varint不完整");
            }
            byte b = buf.get();
            v |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return v;
            }
            shift += 7;
        }
    }

    /**
     * 坐标量化器：量化值 = round(坐标 * 10^precision)，保留小数点后precision位
     */
    private static final class CoordinateQuantizer {
        private final int precision;
        private final double scale;

        private CoordinateQuantizer(int precision) {
            this.precision = precision;
            this.scale = Math.pow(10, precision);
        }

        private int quantize(double v) {
            double q = Math.round(v * scale);
            if (q > Integer.MAX_VALUE || q < Integer.MIN_VALUE) {
                throw new IllegalArgumentException("坐标 " + v + " 在保留 " + precision
                        + " 位小数的量化下超出int32范围，请降低coordinatePrecision");
            }
            return (int) q;
        }

        private List<Integer> quantize(List<Double> values) {
            ArrayList<Integer> res = new ArrayList<>(values.size());
            for (double v : values) {
                res.add(quantize(v));
            }
            return res;
        }
    }

    /**
     * geometry 转 ProtoFeature bytes
     *
     * @param geometry geometry
     * @return ProtoFeature bytes
     */
    public static byte[] geometry2Proto(Geometry geometry) {
        return geometry2ProtoBuilder(geometry).build().toByteArray();
    }

    private static ProtoFeature.Geometry.@NotNull Builder geometry2ProtoBuilder(@Nullable Geometry geometry) {
        return geometry2ProtoBuilder(geometry, null);
    }

    private static ProtoFeature.Geometry.@NotNull Builder geometry2ProtoBuilder(@Nullable Geometry geometry, @Nullable CoordinateQuantizer quantizer) {
        ProtoFeature.Geometry.Builder geometryBuilder = ProtoFeature.Geometry.newBuilder();
        if (null == geometry || geometry.isEmpty()) {
            geometryBuilder.setNullGeometry(nullGeometry);
        } else if (geometry instanceof Point) {
            geometryBuilder.setPoint(point2Proto((Point) geometry, quantizer));
        } else if (geometry instanceof LineString) {
            geometryBuilder.setLineString(lineString2Proto((LineString) geometry, quantizer));

        } else if (geometry instanceof Polygon) {
            geometryBuilder.setPolygon(polygon2Proto((Polygon) geometry, quantizer));

        } else if (geometry instanceof MultiPoint) {
            geometryBuilder.setMultiPoint(multiPoint2Proto((MultiPoint) geometry, quantizer));

        } else if (geometry instanceof MultiLineString) {
            geometryBuilder.setMultiLineString(multiLineString2Proto((MultiLineString) geometry, quantizer));

        } else if (geometry instanceof MultiPolygon) {
            geometryBuilder.setMultiPolygon(multiPolygon2Proto((MultiPolygon) geometry, quantizer));

        } else if (geometry instanceof GeometryCollection) {
            geometryBuilder.setGeometryCollection(geometryCollection2Proto((GeometryCollection) geometry, quantizer));
        } else {
            throw new RuntimeException("未实现的geometry类型 " + geometry.getClass());
        }
        return geometryBuilder;
    }


    /**
     * 将coordinates转换为 xs ys zs list以便放入Proto
     */
    private static final class ProtoCoordinateCell {
        private final @NotNull ArrayList<Double> xs;
        private final @NotNull ArrayList<Double> ys;
        private final @Nullable ArrayList<Double> zs;

        public ProtoCoordinateCell(Coordinate @NotNull [] coordinates) {
            if (Double.isNaN(coordinates[0].getZ())) {
                xs = new ArrayList<>();
                ys = new ArrayList<>();
                zs = null;
                for (Coordinate coordinate : coordinates) {
                    xs.add(coordinate.getX());
                    ys.add(coordinate.getY());
                }
            } else {
                xs = new ArrayList<>();
                ys = new ArrayList<>();
                zs = new ArrayList<>();
                for (Coordinate coordinate : coordinates) {
                    xs.add(coordinate.getX());
                    ys.add(coordinate.getY());
                    zs.add(coordinate.getZ());
                }
            }
        }
    }

    private static ProtoFeature.Point.@NotNull Builder point2Proto(@NotNull Point point, @Nullable CoordinateQuantizer quantizer) {
        Coordinate coordinate = point.getCoordinate();
        ProtoFeature.Point.Builder builder = ProtoFeature.Point.newBuilder();
        if (null != quantizer) {
            builder.setQx(quantizer.quantize(coordinate.getX()));
            builder.setQy(quantizer.quantize(coordinate.getY()));
        } else {
            builder.setX(coordinate.getX());
            builder.setY(coordinate.getY());
        }
        if (!Double.isNaN(coordinate.getZ())) {
            builder.setZ(coordinate.getZ());
        }
        return builder;
    }

    private static ProtoFeature.LineString.@NotNull Builder lineString2Proto(@NotNull LineString lineString, @Nullable CoordinateQuantizer quantizer) {
        ProtoFeature.LineString.Builder builder = ProtoFeature.LineString.newBuilder();
        Coordinate[] coordinates = lineString.getCoordinates();
        ProtoCoordinateCell protoCoordinateCell = new ProtoCoordinateCell(coordinates);
        if (null != quantizer) {
            builder.addAllQxs(quantizer.quantize(protoCoordinateCell.xs));
            builder.addAllQys(quantizer.quantize(protoCoordinateCell.ys));
        } else {
            builder.addAllXs(protoCoordinateCell.xs);
            builder.addAllYs(protoCoordinateCell.ys);
        }
        if (null != protoCoordinateCell.zs) {
            builder.addAllZs(protoCoordinateCell.zs);
        }
        return builder;
    }

    private static ProtoFeature.Polygon.@NotNull Builder polygon2Proto(@NotNull Polygon polygon, @Nullable CoordinateQuantizer quantizer) {
        ProtoFeature.Polygon.Builder builder = ProtoFeature.Polygon.newBuilder();
        List<Integer> separators = new LinkedList<>();

        int holeNum = polygon.getNumInteriorRing();
        Coordinate[] coordinates = new Coordinate[polygon.getNumPoints() - 1 - holeNum];//环的最后一个坐标和第一个相同，所以这里省掉最后一个坐标
        int k = -1;
        Coordinate[] shellCoordinates = polygon.getExteriorRing().getCoordinates();
        for (int x = 0; x < shellCoordinates.length - 1; x++) {//环的最后一个坐标和第一个相同，所以这里省掉最后一个坐标
            k++;
            coordinates[k] = shellCoordinates[x];
        }
        if (holeNum > 0) {
            separators.add(k);
            for (int i = 0; i < holeNum; i++) {
                Coordinate[] childCoordinates = polygon.getInteriorRingN(i).getCoordinates();
                for (int j = 0; j < childCoordinates.length - 1; j++) {//环的最后一个坐标和第一个相同，所以这里省掉最后一个坐标
                    k++;
                    coordinates[k] = childCoordinates[j];
                }
                if (i < holeNum - 1) {
                    separators.add(k);
                }
            }
        }

        ProtoCoordinateCell protoCoordinateCell = new ProtoCoordinateCell(coordinates);
        if (null != quantizer) {
            builder.addAllQxs(quantizer.quantize(protoCoordinateCell.xs));
            builder.addAllQys(quantizer.quantize(protoCoordinateCell.ys));
        } else {
            builder.addAllXs(protoCoordinateCell.xs);
            builder.addAllYs(protoCoordinateCell.ys);
        }
        if (null != protoCoordinateCell.zs) {
            builder.addAllZs(protoCoordinateCell.zs);
        }
        builder.addAllSeparators(separators);
        return builder;
    }

    private static ProtoFeature.MultiPoint.@NotNull Builder multiPoint2Proto(@NotNull MultiPoint multiPoint, @Nullable CoordinateQuantizer quantizer) {
        ProtoFeature.MultiPoint.Builder builder = ProtoFeature.MultiPoint.newBuilder();
        Coordinate[] coordinates = multiPoint.getCoordinates();
        ProtoCoordinateCell protoCoordinateCell = new ProtoCoordinateCell(coordinates);
        if (null != quantizer) {
            builder.addAllQxs(quantizer.quantize(protoCoordinateCell.xs));
            builder.addAllQys(quantizer.quantize(protoCoordinateCell.ys));
        } else {
            builder.addAllXs(protoCoordinateCell.xs);
            builder.addAllYs(protoCoordinateCell.ys);
        }
        if (null != protoCoordinateCell.zs) {
            builder.addAllZs(protoCoordinateCell.zs);
        }
        return builder;
    }

    private static ProtoFeature.MultiLineString.@NotNull Builder multiLineString2Proto(@NotNull MultiLineString multiLineString, @Nullable CoordinateQuantizer quantizer) {
        ProtoFeature.MultiLineString.Builder builder = ProtoFeature.MultiLineString.newBuilder();
        List<Integer> separators = new LinkedList<>();
        int lineNum = multiLineString.getNumGeometries();
        Coordinate[] coordinates = new Coordinate[multiLineString.getNumPoints()];
        int k = -1;
        for (int i = 0; i < lineNum; i++) {
            Coordinate[] childCoordinates = multiLineString.getGeometryN(i).getCoordinates();
            for (Coordinate childCoordinate : childCoordinates) {
                k++;
                coordinates[k] = childCoordinate;
            }
            if (i < lineNum - 1) {
                separators.add(k);
            }
        }
        if (separators.size() > 0) {
            builder.addAllSeparators(separators);
        }
        ProtoCoordinateCell protoCoordinateCell = new ProtoCoordinateCell(coordinates);
        if (null != quantizer) {
            builder.addAllQxs(quantizer.quantize(protoCoordinateCell.xs));
            builder.addAllQys(quantizer.quantize(protoCoordinateCell.ys));
        } else {
            builder.addAllXs(protoCoordinateCell.xs);
            builder.addAllYs(protoCoordinateCell.ys);
        }
        if (null != protoCoordinateCell.zs) {
            builder.addAllZs(protoCoordinateCell.zs);
        }
        return builder;
    }

    private static ProtoFeature.MultiPolygon.@NotNull Builder multiPolygon2Proto(@NotNull MultiPolygon multiPolygon, @Nullable CoordinateQuantizer quantizer) {
        ProtoFeature.MultiPolygon.Builder builder = ProtoFeature.MultiPolygon.newBuilder();
        int polygonNum = multiPolygon.getNumGeometries();
        LinkedList<Integer> coordSeparators = new LinkedList<>();
        LinkedList<Integer> polygonSeparators = new LinkedList<>();
        LinkedList<Coordinate> coordinateList = new LinkedList<>();
        int k = -1;
        int beforePolygonSeparator = 0;
        for (int gi = 0; gi < polygonNum; gi++) {
            Polygon polygon = (Polygon) multiPolygon.getGeometryN(gi);
            int holeNum = polygon.getNumInteriorRing();
            Coordinate[] shellCoordinates = polygon.getExteriorRing().getCoordinates();
            for (int x = 0; x < shellCoordinates.length - 1; x++) {//环的最后一个坐标和第一个相同，所以这里省掉最后一个坐标
                k++;
                coordinateList.add(shellCoordinates[x]);
            }
            coordSeparators.add(k);
            if (holeNum > 0) {
                for (int i = 0; i < holeNum; i++) {
                    Coordinate[] childCoordinates = polygon.getInteriorRingN(i).getCoordinates();
                    for (int j = 0; j < childCoordinates.length - 1; j++) {//环的最后一个坐标和第一个相同，所以这里省掉最后一个坐标
                        k++;
                        coordinateList.add(childCoordinates[j]);
                    }
                    coordSeparators.add(k);
                }
            }
            int currentPolygonSeparator = beforePolygonSeparator + 1 + holeNum;//前一个位置 + 外环 + 内环
            polygonSeparators.add(currentPolygonSeparator);
            beforePolygonSeparator = currentPolygonSeparator;
        }
        coordSeparators.removeLast();
        polygonSeparators.removeLast();

        if (coordSeparators.size() > 0) {
            builder.addAllCoordSeparators(coordSeparators);
        }

        if (polygonSeparators.size() > 0) {
            builder.addAllPolygonSeparators(polygonSeparators);
        }

        Coordinate[] coordinates = new Coordinate[coordinateList.size()];
        coordinateList.toArray(coordinates);
        ProtoCoordinateCell protoCoordinateCell = new ProtoCoordinateCell(coordinates);
        if (null != quantizer) {
            builder.addAllQxs(quantizer.quantize(protoCoordinateCell.xs));
            builder.addAllQys(quantizer.quantize(protoCoordinateCell.ys));
        } else {
            builder.addAllXs(protoCoordinateCell.xs);
            builder.addAllYs(protoCoordinateCell.ys);
        }
        if (null != protoCoordinateCell.zs) {
            builder.addAllZs(protoCoordinateCell.zs);
        }

        return builder;
    }

    private static ProtoFeature.GeometryCollection.Builder geometryCollection2Proto(@NotNull GeometryCollection geometryCollection, @Nullable CoordinateQuantizer quantizer) {
        ProtoFeature.GeometryCollection.Builder builder = ProtoFeature.GeometryCollection.newBuilder();
        for (int i = 0; i < geometryCollection.getNumGeometries(); i++) {
            Geometry geometry = geometryCollection.getGeometryN(i);
            // geometryCollection中不允许null，所以这个检查可以跳过
//            if (null == geometry) {
//                continue;
//            }
            if (geometry instanceof Point) {
                builder.addPoints(point2Proto((Point) geometry, quantizer));
            } else if (geometry instanceof LineString) {
                builder.addLineStrings(lineString2Proto((LineString) geometry, quantizer));
            } else if (geometry instanceof Polygon) {
                builder.addPolygons(polygon2Proto((Polygon) geometry, quantizer));
            } else if (geometry instanceof MultiPoint) {
                builder.addMultiPoints(multiPoint2Proto((MultiPoint) geometry, quantizer));
            } else if (geometry instanceof MultiLineString) {
                builder.addMultiLineStrings(multiLineString2Proto((MultiLineString) geometry, quantizer));
            } else if (geometry instanceof MultiPolygon) {
                builder.addMultiPolygons(multiPolygon2Proto((MultiPolygon) geometry, quantizer));
            } else if (geometry instanceof GeometryCollection) {
                builder.addGeometryCollections(geometryCollection2Proto((GeometryCollection) geometry, quantizer));
            } else {
                throw new RuntimeException("未实现的geometry类型 " + geometry.getClass());
            }
        }
        return builder;
    }

    /**
     * ProtoFeature bytes 转 geometry
     *
     * @param bytes           ProtoFeature bytes
     * @param geometryFactory jts geometryFactory
     * @return geometry
     */
    public static Geometry proto2Geometry(byte @Nullable [] bytes, @NotNull GeometryFactory geometryFactory) {
        if (null == bytes || bytes.length == 0) {
            return null;
        }
        ProtoFeature.Geometry pGeometry;
        try {
            pGeometry = ProtoFeature.Geometry.parseFrom(bytes);
        } catch (InvalidProtocolBufferException e) {
            throw new RuntimeException(e);
        }
        return proto2Geometry(pGeometry, geometryFactory, 0);
    }

    /**
     * @param dequantScale 反量化比例尺(= 10^coordinatePrecision)，几何中的量化坐标需除以该值还原；0表示几何未量化
     */
    private static @Nullable Geometry proto2Geometry(ProtoFeature.@NotNull Geometry pGeometry, @NotNull GeometryFactory geometryFactory, double dequantScale) {
        if (pGeometry.hasPoint()) {
            ProtoFeature.Point pPoint = pGeometry.getPoint();
            return proto2Point(pPoint, geometryFactory, dequantScale);
        }
        if (pGeometry.hasLineString()) {
            ProtoFeature.LineString pLineString = pGeometry.getLineString();
            return proto2LineString(pLineString, geometryFactory, dequantScale);
        }
        if (pGeometry.hasPolygon()) {
            ProtoFeature.Polygon pPolygon = pGeometry.getPolygon();
            return proto2Polygon(pPolygon, geometryFactory, dequantScale);
        }

        if (pGeometry.hasMultiPoint()) {
            ProtoFeature.MultiPoint pMultiPoint = pGeometry.getMultiPoint();
            return proto2MultiPoint(pMultiPoint, geometryFactory, dequantScale);
        }
        if (pGeometry.hasMultiLineString()) {
            ProtoFeature.MultiLineString pMultiLineString = pGeometry.getMultiLineString();
            return proto2MultiLineString(pMultiLineString, geometryFactory, dequantScale);
        }
        if (pGeometry.hasMultiPolygon()) {
            ProtoFeature.MultiPolygon pMultiPolygon = pGeometry.getMultiPolygon();
            return proto2MultiPolygon(pMultiPolygon, geometryFactory, dequantScale);
        }
        if (pGeometry.hasGeometryCollection()) {
            ProtoFeature.GeometryCollection pGeometryCollection = pGeometry.getGeometryCollection();
            return proto2GeometryCollection(pGeometryCollection, geometryFactory, dequantScale);
        }
        if (pGeometry.hasNullGeometry()) {
            return null;
        }
        throw new RuntimeException("解析pGeometry逻辑错误");
    }

    //点的z字段，用以判断点是否有z值
    private static final Descriptors.FieldDescriptor FieldDescriptor_Point_z = ProtoFeature.Point.getDescriptor().findFieldByNumber(ProtoFeature.Point.Z_FIELD_NUMBER);

    //点的qx字段，用以判断点是否包含量化坐标
    private static final Descriptors.FieldDescriptor FieldDescriptor_Point_qx = ProtoFeature.Point.getDescriptor().findFieldByNumber(ProtoFeature.Point.QX_FIELD_NUMBER);

    //FeatureCollection的coordinatePrecision字段，用以判断几何是否量化
    private static final Descriptors.FieldDescriptor FieldDescriptor_FeatureCollection_coordinatePrecision = ProtoFeature.FeatureCollection.getDescriptor().findFieldByNumber(ProtoFeature.FeatureCollection.COORDINATEPRECISION_FIELD_NUMBER);


    private static Coordinate @NotNull [] proto2Coordinates(@NotNull List<Double> xs, @NotNull List<Double> ys, @NotNull List<Double> zs) {
        int n = xs.size();
        Coordinate[] coordinates = new Coordinate[n];
        if (zs.size() != xs.size()) {
            for (int i = 0; i < n; i++) {
                coordinates[i] = new Coordinate(xs.get(i), ys.get(i));
            }
        } else {
            for (int i = 0; i < n; i++) {
                coordinates[i] = new Coordinate(xs.get(i), ys.get(i), zs.get(i));
            }
        }
        return coordinates;
    }

    private static void checkDequantScale(double dequantScale) {
        if (dequantScale <= 0) {
            throw new RuntimeException("几何中包含量化坐标(qxs/qys)，但未提供量化精度(FeatureCollection.coordinatePrecision)。" +
                    "量化坐标数据需经featureCollection上下文或protoCompressed2featureCollection解析");
        }
    }

    private static Coordinate @NotNull [] proto2QuantizedCoordinates(@NotNull List<Integer> qxs, @NotNull List<Integer> qys,
                                                                     @NotNull List<Double> zs, double dequantScale) {
        int n = qxs.size();
        Coordinate[] coordinates = new Coordinate[n];
        if (zs.size() != n) {
            for (int i = 0; i < n; i++) {
                coordinates[i] = new Coordinate(qxs.get(i) / dequantScale, qys.get(i) / dequantScale);
            }
        } else {
            for (int i = 0; i < n; i++) {
                coordinates[i] = new Coordinate(qxs.get(i) / dequantScale, qys.get(i) / dequantScale, zs.get(i));
            }
        }
        return coordinates;
    }

    private static Coordinate[] @NotNull [] separatorCoordinates(Coordinate @NotNull [] coordinates, @NotNull List<Integer> separators) {
        Coordinate[][] separatorCoordinates = new Coordinate[separators.size() + 1][];
        int idx = 0;
        int i = 0;
        int beforeSeparator = 0;
        for (int separator : separators) {
            separator = separator + 1;
            int k = 0;
            Coordinate[] subCoordinate = new Coordinate[separator - beforeSeparator];
            for (; i < separator; i++) {
                subCoordinate[k] = coordinates[i];
                k++;
            }
            separatorCoordinates[idx] = subCoordinate;
            beforeSeparator = separator;
            idx++;
        }

        int k = 0;
        Coordinate[] subCoordinate = new Coordinate[coordinates.length - i];
        for (; i < coordinates.length; i++) {
            subCoordinate[k] = coordinates[i];
            k++;
        }
        separatorCoordinates[idx] = subCoordinate;
        return separatorCoordinates;
    }

    private static Point proto2Point(ProtoFeature.@NotNull Point pPoint, @NotNull GeometryFactory geometryFactory, double dequantScale) {
        Coordinate coordinate;
        if (pPoint.hasField(FieldDescriptor_Point_qx)) {
            checkDequantScale(dequantScale);
            coordinate = new Coordinate(pPoint.getQx() / dequantScale, pPoint.getQy() / dequantScale);
        } else {
            coordinate = new Coordinate(pPoint.getX(), pPoint.getY());
        }
        if (pPoint.hasField(FieldDescriptor_Point_z)) {
            coordinate.setZ(pPoint.getZ());
        }
        return geometryFactory.createPoint(coordinate);
    }

    private static LineString proto2LineString(ProtoFeature.@NotNull LineString pLineString, @NotNull GeometryFactory geometryFactory, double dequantScale) {
        Coordinate[] coordinates;
        if (pLineString.getQxsCount() > 0) {
            checkDequantScale(dequantScale);
            coordinates = proto2QuantizedCoordinates(pLineString.getQxsList(), pLineString.getQysList(), pLineString.getZsList(), dequantScale);
        } else {
            coordinates = proto2Coordinates(pLineString.getXsList(), pLineString.getYsList(), pLineString.getZsList());
        }
        return geometryFactory.createLineString(coordinates);
    }

    private static LinearRing coordinates2LinearRing(Coordinate @NotNull [] coordinates, @NotNull GeometryFactory geometryFactory) {
        //coordinates的最后一个坐标被省略了，所以这里手工补上后才能转为环
        Coordinate[] ringCoordinates = new Coordinate[coordinates.length + 1];
        System.arraycopy(coordinates, 0, ringCoordinates, 0, coordinates.length);
        ringCoordinates[coordinates.length] = coordinates[0].copy();
        return geometryFactory.createLinearRing(ringCoordinates);
    }

    private static Polygon proto2Polygon(Coordinate[] @NotNull [] separatorCoordinates, @NotNull GeometryFactory geometryFactory) {
        LinearRing shell = coordinates2LinearRing(separatorCoordinates[0], geometryFactory);
        LinearRing[] holes = new LinearRing[separatorCoordinates.length - 1];
        for (int i = 1; i < separatorCoordinates.length; i++) {
            holes[i - 1] = coordinates2LinearRing(separatorCoordinates[i], geometryFactory);
        }
        return geometryFactory.createPolygon(shell, holes);
    }

    private static Polygon proto2Polygon(ProtoFeature.@NotNull Polygon pPolygon, @NotNull GeometryFactory geometryFactory, double dequantScale) {
        Coordinate[] coordinates;
        if (pPolygon.getQxsCount() > 0) {
            checkDequantScale(dequantScale);
            coordinates = proto2QuantizedCoordinates(pPolygon.getQxsList(), pPolygon.getQysList(), pPolygon.getZsList(), dequantScale);
        } else {
            coordinates = proto2Coordinates(pPolygon.getXsList(), pPolygon.getYsList(), pPolygon.getZsList());
        }
        List<Integer> separators = pPolygon.getSeparatorsList();
        if (separators.size() == 0) {
            return geometryFactory.createPolygon(coordinates2LinearRing(coordinates, geometryFactory));
        } else {
            return proto2Polygon(separatorCoordinates(coordinates, separators), geometryFactory);
        }
    }

    private static MultiPoint proto2MultiPoint(ProtoFeature.@NotNull MultiPoint pMultiPoint, @NotNull GeometryFactory geometryFactory, double dequantScale) {
        Coordinate[] coordinates;
        if (pMultiPoint.getQxsCount() > 0) {
            checkDequantScale(dequantScale);
            coordinates = proto2QuantizedCoordinates(pMultiPoint.getQxsList(), pMultiPoint.getQysList(), pMultiPoint.getZsList(), dequantScale);
        } else {
            coordinates = proto2Coordinates(pMultiPoint.getXsList(), pMultiPoint.getYsList(), pMultiPoint.getZsList());
        }
        return geometryFactory.createMultiPointFromCoords(coordinates);
    }


    private static MultiLineString proto2MultiLineString(ProtoFeature.@NotNull MultiLineString pMultiLineString, @NotNull GeometryFactory geometryFactory, double dequantScale) {
        Coordinate[] coordinates;
        if (pMultiLineString.getQxsCount() > 0) {
            checkDequantScale(dequantScale);
            coordinates = proto2QuantizedCoordinates(pMultiLineString.getQxsList(), pMultiLineString.getQysList(), pMultiLineString.getZsList(), dequantScale);
        } else {
            coordinates = proto2Coordinates(pMultiLineString.getXsList(), pMultiLineString.getYsList(), pMultiLineString.getZsList());
        }
        List<Integer> separators = pMultiLineString.getSeparatorsList();
        if (separators.size() == 0) {
            return geometryFactory.createMultiLineString(new LineString[]{geometryFactory.createLineString(coordinates)});
        } else {
            Coordinate[][] separatorCoordinates = separatorCoordinates(coordinates, separators);
            LineString[] lineStrings = new LineString[separatorCoordinates.length];
            for (int i = 0; i < lineStrings.length; i++) {
                lineStrings[i] = geometryFactory.createLineString(separatorCoordinates[i]);
            }
            return geometryFactory.createMultiLineString(lineStrings);
        }
    }

    private static MultiPolygon proto2MultiPolygon(ProtoFeature.@NotNull MultiPolygon pMultiPolygon, @NotNull GeometryFactory geometryFactory, double dequantScale) {
        Coordinate[] coordinates;
        if (pMultiPolygon.getQxsCount() > 0) {
            checkDequantScale(dequantScale);
            coordinates = proto2QuantizedCoordinates(pMultiPolygon.getQxsList(), pMultiPolygon.getQysList(), pMultiPolygon.getZsList(), dequantScale);
        } else {
            coordinates = proto2Coordinates(pMultiPolygon.getXsList(), pMultiPolygon.getYsList(), pMultiPolygon.getZsList());
        }
        ArrayList<Integer> polygonSeparators;
        {
            List<Integer> list = pMultiPolygon.getPolygonSeparatorsList();
            polygonSeparators = new ArrayList<>(list.size() + 1);
            polygonSeparators.addAll(list);
        }

        List<Integer> coordSeparators = pMultiPolygon.getCoordSeparatorsList();
        if (polygonSeparators.size() == 0) {
            Polygon polygon = geometryFactory.createPolygon(coordinates2LinearRing(coordinates, geometryFactory));
            return geometryFactory.createMultiPolygon(new Polygon[]{polygon});
        } else {
            Polygon[] polygons = new Polygon[polygonSeparators.size() + 1];
            int idx = 0;
            int beforePolygonSeparator = 0;
            Coordinate[][] separatorCoordinates = separatorCoordinates(coordinates, coordSeparators);
            polygonSeparators.add(separatorCoordinates.length);
            for (int polygonSeparator : polygonSeparators) {
                Coordinate[][] subSeparatorCoordinates = new Coordinate[polygonSeparator - beforePolygonSeparator][];
                int i1 = 0;
                for (int i = beforePolygonSeparator; i < polygonSeparator; i++) {
                    subSeparatorCoordinates[i1] = separatorCoordinates[i];
                    i1++;
                }
                Polygon polygon = proto2Polygon(subSeparatorCoordinates, geometryFactory);
                polygons[idx] = polygon;
                idx++;
                beforePolygonSeparator = polygonSeparator;
            }
            return geometryFactory.createMultiPolygon(polygons);
        }
    }

    private static GeometryCollection proto2GeometryCollection(ProtoFeature.@NotNull GeometryCollection pGeometryCollection, @NotNull GeometryFactory geometryFactory, double dequantScale) {
        List<Geometry> geometryList = new LinkedList<>();
        for (ProtoFeature.Point point : pGeometryCollection.getPointsList()) {
            geometryList.add(proto2Point(point, geometryFactory, dequantScale));
        }

        for (ProtoFeature.LineString lineString : pGeometryCollection.getLineStringsList()) {
            geometryList.add(proto2LineString(lineString, geometryFactory, dequantScale));
        }

        for (ProtoFeature.Polygon polygon : pGeometryCollection.getPolygonsList()) {
            geometryList.add(proto2Polygon(polygon, geometryFactory, dequantScale));
        }

        for (ProtoFeature.MultiPoint multiPoint : pGeometryCollection.getMultiPointsList()) {
            geometryList.add(proto2MultiPoint(multiPoint, geometryFactory, dequantScale));
        }

        for (ProtoFeature.MultiLineString multiLineString : pGeometryCollection.getMultiLineStringsList()) {
            geometryList.add(proto2MultiLineString(multiLineString, geometryFactory, dequantScale));
        }

        for (ProtoFeature.MultiPolygon multiPolygon : pGeometryCollection.getMultiPolygonsList()) {
            geometryList.add(proto2MultiPolygon(multiPolygon, geometryFactory, dequantScale));
        }

        for (ProtoFeature.GeometryCollection geometryCollection : pGeometryCollection.getGeometryCollectionsList()) {
            geometryList.add(proto2GeometryCollection(geometryCollection, geometryFactory, dequantScale));
        }

        Geometry[] geometries = new Geometry[geometryList.size()];
        geometryList.toArray(geometries);
        return geometryFactory.createGeometryCollection(geometries);
    }

    /**
     * Feature 转 ProtoFeature bytes
     *
     * @param feature Feature
     * @return ProtoFeature bytes
     */
    public static byte[] feature2Proto(@NotNull Feature feature) {
        FeatureCollection fc = new FeatureCollection();
        fc.setFeatures(List.of(feature));
        return featureCollection2Proto(fc);
    }

    private static ProtoFeature.Map.Builder putPropertiesToCell(@NotNull Map<String, Object> properties, ToProtoKeyValueCell keyValueCell) {
        ProtoFeature.Map.Builder propertiesBuilder = ProtoFeature.Map.newBuilder();
        properties.forEach((k, v) -> {
            if (null == v) {
                return;
            }
            PropertiesSetter setter = getPropertiesSetter(v);
            setter.setKey(propertiesBuilder, keyValueCell, k);
            setter.setValue(propertiesBuilder, keyValueCell, v);
        });
        return propertiesBuilder;
    }

    /**
     * FeatureCollection 转 ProtoFeature bytes
     *
     * @param featureCollection FeatureCollection
     * @return ProtoFeature bytes
     */
    public static byte[] featureCollection2Proto(@NotNull FeatureCollection featureCollection) {
        return featureCollection2ProtoBytes(featureCollection, new ToProtoKeyValueCell(), null, false);
    }

    private static byte[] featureCollection2ProtoBytes(@NotNull FeatureCollection featureCollection,
                                                       @NotNull ToProtoKeyValueCell keyValueCell, @Nullable CoordinateQuantizer quantizer,
                                                       boolean frontCodingStringValues) {
        ProtoFeature.FeatureCollection.Builder builder = ProtoFeature.FeatureCollection.newBuilder();
        //转换头信息
        if (null != featureCollection.getHeaders()) {
            ProtoFeature.Map.Builder propertiesBuilder = putPropertiesToCell(featureCollection.getHeaders(), keyValueCell);
            builder.setHeaders(propertiesBuilder);
        }
        //转换features
        if (null != featureCollection.getFeatures()) {
            for (Feature feature : featureCollection.getFeatures()) {
                //properties转换
                Map<String, Object> properties = feature.getProperties();
                if (null != properties) {
                    ProtoFeature.Map.Builder propertiesBuilder = putPropertiesToCell(properties, keyValueCell);
                    builder.addPropertiess(propertiesBuilder);
                } else {
                    builder.addPropertiess(nullMap);
                }
                //geometry转换
                Geometry geometry = feature.getGeometry();
                ProtoFeature.Geometry.Builder geometryBuilder = geometry2ProtoBuilder(geometry, quantizer);
                builder.addGeometries(geometryBuilder);
            }
        }
        if (null != quantizer) {
            builder.setCoordinatePrecision(quantizer.precision);
        }
        if (frontCodingStringValues && keyValueCell.stringValues.size() > 0) {
            //stringValues改为front-coding编码存储(stringValues本身不再写出)
            builder.setFrontCodedStringValues(ByteString.copyFrom(frontCode(keyValueCell.stringValues.toList())));
            keyValueCell.toProto(builder, true);
        } else {
            keyValueCell.toProto(builder, false);
        }
        return builder.build().toByteArray();
    }

    private interface PropertiesSetter {
        /**
         * 向一个mapBuilder中添加key
         *
         * @param propertiesBuilder propertiesBuilder
         * @param keyValueCell      keyValueCell
         * @param key               key
         */
        void setKey(ProtoFeature.Map.Builder propertiesBuilder, ToProtoKeyValueCell keyValueCell, String key);

        /**
         * 向一个mapBuilder中添加T vaule
         *
         * @param propertiesBuilder propertiesBuilder
         * @param keyValueCell      keyValueCell
         * @param value             T vaule
         */
        void setValue(ProtoFeature.Map.Builder propertiesBuilder, ToProtoKeyValueCell keyValueCell, Object value);

        /**
         * 向一个listBuilder中添加<T> vaule
         *
         * @param propertiesBuilder propertiesBuilder
         * @param keyValueCell      keyValueCell
         * @param value             <T> vaule
         */
        void setValue(ProtoFeature.List.Builder propertiesBuilder, ToProtoKeyValueCell keyValueCell, Object value);
    }

    /**
     * properties存放的是key id、value id,KeyValueCell对象存放id和实际值的映射关系
     */
    private static final class ToProtoKeyValueCell {
        private static final class ReusableIndex<T> {
            //自增id
            private int index = 0;
            //实际值-id对应关系
            private final HashMap<T, Integer> indexMap = new HashMap<>();
            //按id顺序存放的value值
            private final List<T> sortList = new LinkedList<>();

            public @NotNull Integer getId(T t) {
//                if (index < 0) {
//                    throw new RuntimeException("值数量超过上限 " + Integer.MAX_VALUE);
//                }
                Integer id = indexMap.get(t);
                if (id != null) {
                    return id;
                }
                id = index;
                indexMap.put(t, id);
                index++;
                sortList.add(t);
                return id;
            }

            //输出一个按id顺序的t list
            public @NotNull List<T> toList() {
                return sortList;
            }

            public int size() {
                return index;
            }

            /**
             * 预填索引：按给定顺序(id即迭代顺序)先行注册一批值，之后转换时getId返回的即预填的有序id。
             * 用于stringValues的字典序排序——排序后共享前缀在串池中相邻，后续压缩(如DEFLATE)能获得更好收益
             */
            public void preSeed(@NotNull Collection<T> sortedValues) {
                for (T t : sortedValues) {
                    Integer id = indexMap.get(t);
                    if (null != id) {
                        continue;
                    }
                    indexMap.put(t, index);
                    index++;
                    sortList.add(t);
                }
            }
        }


        private final ReusableIndex<String> keys = new ReusableIndex<>();
        private final ReusableIndex<Double> doubleValues = new ReusableIndex<>();
        private final ReusableIndex<Float> floatValues = new ReusableIndex<>();
        private final ReusableIndex<Integer> sint32Values = new ReusableIndex<>();
        private final ReusableIndex<Long> sint64Values = new ReusableIndex<>();
        private final ReusableIndex<String> stringValues = new ReusableIndex<>();
        private final ReusableIndex<byte[]> bytesValues = new ReusableIndex<>();

        public void toProto(ProtoFeature.FeatureCollection.@NotNull Builder builder, boolean skipStringValues) {
            if (keys.size() == 0) {
                return;
            }
            builder.addAllKeys(keys.toList());
            if (doubleValues.size() > 0) {
                builder.addAllDoubleValues(doubleValues.toList());
            }
            if (floatValues.size() > 0) {
                builder.addAllFloatValues(floatValues.toList());
            }
            if (sint32Values.size() > 0) {
                builder.addAllSint32Values(sint32Values.toList());
            }
            if (sint64Values.size() > 0) {
                builder.addAllSint64Values(sint64Values.toList());
            }
            if (stringValues.size() > 0 && !skipStringValues) {
                builder.addAllStringValues(stringValues.toList());
            }
            if (bytesValues.size() > 0) {
                // bytes比较特殊,需要转成ByteString，所以不用toList单独写一下
                @NotNull List<byte[]> list = bytesValues.toList();
                ArrayList<ByteString> res = new ArrayList<>(list.size());
                for (byte[] bytes : list) {
                    res.add(ByteString.copyFrom(bytes));
                }
                builder.addAllBytesValues(res);
            }
        }

    }


    private static final @NotNull Map<Class, PropertiesSetter> propertiesSetterMap;
    private static final @NotNull PropertiesSetter listPropertiesSetter;
    private static final @NotNull PropertiesSetter mapPropertiesSetter;

    static {
        PropertiesSetter doublePropertiesSetter = new PropertiesSetter() {
            @Override
            public void setKey(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, String key) {
                propertiesBuilder.addDoubleKeyIds(keyValueCell.keys.getId(key));
            }

            @Override
            public void setValue(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addDoubleValueIds(keyValueCell.doubleValues.getId((Double) value));
            }

            @Override
            public void setValue(ProtoFeature.List.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addIndexes(doubleValueIdsIndex);
                propertiesBuilder.addDoubleValueIds(keyValueCell.doubleValues.getId((Double) value));
            }
        };

        PropertiesSetter floatPropertiesSetter = new PropertiesSetter() {
            @Override
            public void setKey(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, String key) {
                propertiesBuilder.addFloatKeyIds(keyValueCell.keys.getId(key));
            }

            @Override
            public void setValue(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addFloatValueIds(keyValueCell.floatValues.getId((Float) value));
            }

            @Override
            public void setValue(ProtoFeature.List.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addIndexes(floatValueIdsIndex);
                propertiesBuilder.addFloatValueIds(keyValueCell.floatValues.getId((Float) value));
            }
        };

        PropertiesSetter sint32PropertiesSetter = new PropertiesSetter() {
            @Override
            public void setKey(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, String key) {
                propertiesBuilder.addSint32KeyIds(keyValueCell.keys.getId(key));
            }

            @Override
            public void setValue(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addSint32ValueIds(keyValueCell.sint32Values.getId((Integer) value));
            }

            @Override
            public void setValue(ProtoFeature.List.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addIndexes(sint32ValueIdsIndex);
                propertiesBuilder.addSint32ValueIds(keyValueCell.sint32Values.getId((Integer) value));
            }
        };

        PropertiesSetter sint64PropertiesSetter = new PropertiesSetter() {
            @Override
            public void setKey(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, String key) {
                propertiesBuilder.addSint64KeyIds(keyValueCell.keys.getId(key));
            }

            @Override
            public void setValue(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addSint64ValueIds(keyValueCell.sint64Values.getId((Long) value));
            }

            @Override
            public void setValue(ProtoFeature.List.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addIndexes(sint64ValueIdsIndex);
                propertiesBuilder.addSint64ValueIds(keyValueCell.sint64Values.getId((Long) value));
            }
        };

        PropertiesSetter boolPropertiesSetter = new PropertiesSetter() {
            @Override
            public void setKey(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, String key) {
                propertiesBuilder.addBoolKeyIds(keyValueCell.keys.getId(key));
            }

            @Override
            public void setValue(ProtoFeature.Map.@NotNull Builder propertiesBuilder, ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addBoolValues((Boolean) value);
            }

            @Override
            public void setValue(ProtoFeature.List.@NotNull Builder propertiesBuilder, ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addIndexes(boolValuesIndex);
                propertiesBuilder.addBoolValues((Boolean) value);
            }
        };

        PropertiesSetter stringPropertiesSetter = new PropertiesSetter() {
            @Override
            public void setKey(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, String key) {
                propertiesBuilder.addStringKeyIds(keyValueCell.keys.getId(key));
            }

            @Override
            public void setValue(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addStringValueIds(keyValueCell.stringValues.getId((String) value));
            }

            @Override
            public void setValue(ProtoFeature.List.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addIndexes(stringValueIdsIndex);
                propertiesBuilder.addStringValueIds(keyValueCell.stringValues.getId((String) value));
            }
        };

        PropertiesSetter bytesPropertiesSetter = new PropertiesSetter() {
            @Override
            public void setKey(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, String key) {
                propertiesBuilder.addBytesKeyIds(keyValueCell.keys.getId(key));
            }

            @Override
            public void setValue(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addBytesValueIds(keyValueCell.bytesValues.getId((byte[]) value));
            }

            @Override
            public void setValue(ProtoFeature.List.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addIndexes(bytesValueIdsIndex);
                propertiesBuilder.addBytesValueIds(keyValueCell.bytesValues.getId((byte[]) value));
            }
        };

        mapPropertiesSetter = new PropertiesSetter() {
            @Override
            public void setKey(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, String key) {
                propertiesBuilder.addSubMapKeyIds(keyValueCell.keys.getId(key));
            }

            @Override
            public void setValue(ProtoFeature.Map.@NotNull Builder propertiesBuilder, ToProtoKeyValueCell keyValueCell, Object value) {
                ProtoFeature.Map.Builder subBuilder = createMapBuilder(keyValueCell, value);
                propertiesBuilder.addSubMapValues(subBuilder);
            }

            @Override
            public void setValue(ProtoFeature.List.@NotNull Builder propertiesBuilder, ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addIndexes(mapValuesIndex);
                ProtoFeature.Map.Builder subBuilder = createMapBuilder(keyValueCell, value);
                propertiesBuilder.addMapValues(subBuilder);
            }

            private ProtoFeature.Map.Builder createMapBuilder(ToProtoKeyValueCell keyValueCell, Object value) {
                Map<String, Object> subProperties = (Map<String, Object>) value;
                ProtoFeature.Map.Builder subBuilder = putPropertiesToCell(subProperties, keyValueCell);
                return subBuilder;
            }
        };

        listPropertiesSetter = new PropertiesSetter() {
            @Override
            public void setKey(ProtoFeature.Map.@NotNull Builder propertiesBuilder, @NotNull ToProtoKeyValueCell keyValueCell, String key) {
                propertiesBuilder.addListKeyIds(keyValueCell.keys.getId(key));
            }

            @Override
            public void setValue(ProtoFeature.Map.@NotNull Builder propertiesBuilder, ToProtoKeyValueCell keyValueCell, Object value) {
                ProtoFeature.List.Builder listBuilder = createListBuilder(keyValueCell, value);
                propertiesBuilder.addListValues(listBuilder);
            }

            @Override
            public void setValue(ProtoFeature.List.@NotNull Builder propertiesBuilder, ToProtoKeyValueCell keyValueCell, Object value) {
                propertiesBuilder.addIndexes(subListValuesIndex);
                ProtoFeature.List.Builder listBuilder = createListBuilder(keyValueCell, value);
                propertiesBuilder.addSubListValues(listBuilder);
            }

            private ProtoFeature.List.Builder createListBuilder(ToProtoKeyValueCell keyValueCell, Object value) {
                ProtoFeature.List.Builder builder = ProtoFeature.List.newBuilder();
                List<Object> listProperties = (List<Object>) value;
                for (Object v : listProperties) {
                    if (null == v) {
                        continue;
                    }
                    PropertiesSetter setter = getPropertiesSetter(v);
                    setter.setValue(builder, keyValueCell, v);
                }
                return builder;
            }
        };
        Map.Entry<Class, PropertiesSetter>[] entries = new Map.Entry[]{
                new AbstractMap.SimpleEntry(double.class, doublePropertiesSetter),
                new AbstractMap.SimpleEntry(Double.class, doublePropertiesSetter),
                new AbstractMap.SimpleEntry(float.class, floatPropertiesSetter),
                new AbstractMap.SimpleEntry(Float.class, floatPropertiesSetter),
                new AbstractMap.SimpleEntry(int.class, sint32PropertiesSetter),
                new AbstractMap.SimpleEntry(Integer.class, sint32PropertiesSetter),
                new AbstractMap.SimpleEntry(long.class, sint64PropertiesSetter),
                new AbstractMap.SimpleEntry(Long.class, sint64PropertiesSetter),
                new AbstractMap.SimpleEntry(boolean.class, boolPropertiesSetter),
                new AbstractMap.SimpleEntry(Boolean.class, boolPropertiesSetter),
                new AbstractMap.SimpleEntry(String.class, stringPropertiesSetter),
                new AbstractMap.SimpleEntry(byte[].class, bytesPropertiesSetter),
                new AbstractMap.SimpleEntry(HashMap.class, mapPropertiesSetter),
                new AbstractMap.SimpleEntry(ArrayList.class, listPropertiesSetter),
                new AbstractMap.SimpleEntry(LinkedList.class, listPropertiesSetter),
        };
        propertiesSetterMap = Map.ofEntries(entries);
    }

    private static PropertiesSetter getPropertiesSetter(@NotNull Object value) {
        PropertiesSetter setter = propertiesSetterMap.get(value.getClass());
        if (null == setter) {
            if (value instanceof Map) {
                setter = mapPropertiesSetter;
            } else if (value instanceof List) {
                setter = listPropertiesSetter;
            } else {
                throw new RuntimeException("未知对象类型 " + value.getClass());
            }
        }
        return setter;
    }


    /**
     * ProtoFeature bytes 转 Feature
     *
     * @param bytes           ProtoFeature bytes
     * @param geometryFactory jts GeometryFactory
     * @return Feature
     */
    public static Feature proto2feature(byte[] bytes, @NotNull GeometryFactory geometryFactory) {
        FeatureCollection fc = proto2featureCollection(bytes, geometryFactory);
        return fc.getFeatures().get(0);
    }

    /**
     * ProtoFeature bytes 转 FeatureCollection
     *
     * @param bytes           ProtoFeature bytes
     * @param geometryFactory jts GeometryFactory
     * @return FeatureCollection
     */
    public static @NotNull FeatureCollection proto2featureCollection(byte[] bytes, @NotNull GeometryFactory geometryFactory) {
        ProtoFeature.FeatureCollection pFeatureCollection;
        try {
            pFeatureCollection = ProtoFeature.FeatureCollection.parseFrom(bytes);
        } catch (InvalidProtocolBufferException e) {
            throw new RuntimeException(e);
        }
        FeatureCollection featureCollection = new FeatureCollection();

        //构造Properties 真实值
        FromProtoKeyValueCell keyValueCell = new FromProtoKeyValueCell(pFeatureCollection);

        //读取坐标量化精度声明(若有)，后续几何按 实际坐标 = 量化值/10^precision 反量化
        double dequantScale = 0;
        if (pFeatureCollection.hasField(FieldDescriptor_FeatureCollection_coordinatePrecision)) {
            dequantScale = Math.pow(10, pFeatureCollection.getCoordinatePrecision());
        }

        //构造headers
        if (pFeatureCollection.hasHeaders()) {
            ProtoFeature.Map pHeaders = pFeatureCollection.getHeaders();
            Map<String, Object> headers = keyValueCell.parseProperties(pHeaders);
            featureCollection.setHeaders(headers);
        }

        //构造feature
        int featureNum = pFeatureCollection.getGeometriesCount();
        ArrayList<Feature> features = new ArrayList<>(featureNum);
        for (int i = 0; i < featureNum; i++) {
            Feature feature = new Feature();

            //geometry转换
            ProtoFeature.Geometry pGeometry = pFeatureCollection.getGeometries(i);
            Geometry geometry = proto2Geometry(pGeometry, geometryFactory, dequantScale);
            feature.setGeometry(geometry);
            //properties转换
            ProtoFeature.Map pProperties = pFeatureCollection.getPropertiess(i);
            feature.setProperties(keyValueCell.parseProperties(pProperties));

            features.add(feature);
        }
        featureCollection.setFeatures(features);

        return featureCollection;
    }

    /**
     * properties存放的是key id、value id,KeyValueCell对象存放id和实际值的映射关系
     */
    private static final class FromProtoKeyValueCell {
        private final @NotNull HashMap<Integer, String> keyMap;
        private final @NotNull HashMap<Integer, Double> doubleValueMap;
        private final @NotNull HashMap<Integer, Float> floatValueMap;
        private final @NotNull HashMap<Integer, Integer> sint32ValueMap;
        private final @NotNull HashMap<Integer, Long> sint64ValueMap;
        private final @NotNull HashMap<Integer, String> stringValueMap;
        private final @NotNull HashMap<Integer, byte[]> bytesValueMap;

        public FromProtoKeyValueCell(ProtoFeature.@NotNull FeatureCollection pFeatureCollection) {
            int n;
            n = pFeatureCollection.getKeysCount();
            keyMap = new HashMap<>(n);
            for (int i = 0; i < n; i++) {
                keyMap.put(i, pFeatureCollection.getKeys(i));
            }

            n = pFeatureCollection.getDoubleValuesCount();
            doubleValueMap = new HashMap<>(n);
            for (int i = 0; i < n; i++) {
                doubleValueMap.put(i, pFeatureCollection.getDoubleValues(i));
            }

            n = pFeatureCollection.getFloatValuesCount();
            floatValueMap = new HashMap<>(n);
            for (int i = 0; i < n; i++) {
                floatValueMap.put(i, pFeatureCollection.getFloatValues(i));
            }

            n = pFeatureCollection.getSint32ValuesCount();
            sint32ValueMap = new HashMap<>(n);
            for (int i = 0; i < n; i++) {
                sint32ValueMap.put(i, pFeatureCollection.getSint32Values(i));
            }

            n = pFeatureCollection.getSint64ValuesCount();
            sint64ValueMap = new HashMap<>(n);
            for (int i = 0; i < n; i++) {
                sint64ValueMap.put(i, pFeatureCollection.getSint64Values(i));
            }


            if (pFeatureCollection.hasFrontCodedStringValues()) {
                //front-coding编码的stringValues，解码还原为等价的id-字符串映射
                List<String> strings = frontDecode(pFeatureCollection.getFrontCodedStringValues().toByteArray());
                stringValueMap = new HashMap<>(strings.size());
                for (int i = 0; i < strings.size(); i++) {
                    stringValueMap.put(i, strings.get(i));
                }
            } else {
                n = pFeatureCollection.getStringValuesCount();
                stringValueMap = new HashMap<>(n);
                for (int i = 0; i < n; i++) {
                    stringValueMap.put(i, pFeatureCollection.getStringValues(i));
                }
            }

            n = pFeatureCollection.getBytesValuesCount();
            bytesValueMap = new HashMap<>(n);
            for (int i = 0; i < n; i++) {
                bytesValueMap.put(i, pFeatureCollection.getBytesValues(i).toByteArray());
            }
        }

        private static void putValueToMap(@NotNull HashMap<String, Object> map, @Nullable List<Integer> keyIdList, @NotNull List<Integer> valueIdList
                , @NotNull HashMap<Integer, String> keyMap, @NotNull Map<Integer, ?> valueMap) {
            if (null == keyIdList || keyIdList.size() == 0) {
                return;
            }
            Iterator<Integer> keyIdIterator = keyIdList.iterator();
            Iterator<Integer> valueIdIterator = valueIdList.iterator();
            while (keyIdIterator.hasNext()) {
                Integer keyId = keyIdIterator.next();
                Integer valueId = valueIdIterator.next();
                String key = keyMap.get(keyId);
                Object value = valueMap.get(valueId);
                map.put(key, value);
            }
        }

        private @NotNull HashMap<String, Object> parseMap(ProtoFeature.@NotNull Map pMap) {
            HashMap<String, Object> map = new HashMap<>();
            //基本值
            putValueToMap(map, pMap.getDoubleKeyIdsList(), pMap.getDoubleValueIdsList(), keyMap, doubleValueMap);
            putValueToMap(map, pMap.getFloatKeyIdsList(), pMap.getFloatValueIdsList(), keyMap, floatValueMap);
            putValueToMap(map, pMap.getSint32KeyIdsList(), pMap.getSint32ValueIdsList(), keyMap, sint32ValueMap);
            putValueToMap(map, pMap.getSint64KeyIdsList(), pMap.getSint64ValueIdsList(), keyMap, sint64ValueMap);
            {
                // bool直接存值，所以单独处理
                Iterator<Integer> keyIdIterator = pMap.getBoolKeyIdsList().iterator();
                Iterator<Boolean> valueIterator = pMap.getBoolValuesList().stream().iterator();
                while (keyIdIterator.hasNext()) {
                    Integer keyId = keyIdIterator.next();
                    boolean value = valueIterator.next();
                    String key = keyMap.get(keyId);
                    map.put(key, value);
                }
            }
            putValueToMap(map, pMap.getStringKeyIdsList(), pMap.getStringValueIdsList(), keyMap, stringValueMap);
            putValueToMap(map, pMap.getBytesKeyIdsList(), pMap.getBytesValueIdsList(), keyMap, bytesValueMap);
            {
                //subMap
                List<Integer> keyIdList = pMap.getSubMapKeyIdsList();
                if (keyIdList.size() > 0) {
                    Iterator<Integer> keyIdIterator = keyIdList.iterator();
                    Iterator<ProtoFeature.Map> valueIdIterator = pMap.getSubMapValuesList().iterator();
                    while (keyIdIterator.hasNext()) {
                        Integer keyId = keyIdIterator.next();
                        String key = keyMap.get(keyId);
                        ProtoFeature.Map subPMap = valueIdIterator.next();
                        HashMap<String, Object> subMap = parseMap(subPMap);
                        map.put(key, subMap);
                    }
                }
            }
            {
                //list
                List<Integer> keyIdList = pMap.getListKeyIdsList();
                if (keyIdList.size() > 0) {
                    Iterator<Integer> keyIdIterator = keyIdList.iterator();
                    Iterator<ProtoFeature.List> valueIdIterator = pMap.getListValuesList().iterator();
                    while (keyIdIterator.hasNext()) {
                        Integer keyId = keyIdIterator.next();
                        String key = keyMap.get(keyId);
                        ProtoFeature.List pList = valueIdIterator.next();
                        ArrayList<Object> list = parseList(pList);
                        map.put(key, list);
                    }
                }
            }
            return map;
        }

        private @NotNull ArrayList<Object> parseList(ProtoFeature.@NotNull List pList) {
            // indexes 标注list中的第n个元素的类型是什么类型，如[1L,2D,'SSS'] 的indexes为 [5,2,7]
            /*
            	// valueId/value
                repeated int32 doubleValueIds = 2;
                repeated int32 floatValueIds = 3;
                repeated int32 sint32ValueIds = 4;
                repeated int32 sint64ValueIds = 5;
                repeated bool boolValues = 6;
                repeated int32 stringValueIds = 7;
                repeated int32 bytesValueIds = 8;
                // map
                repeated Map mapValues = 9;
                // children
                repeated List subListValues = 10;
            * */
            List<Integer> indexes = pList.getIndexesList();
            Iterator<Integer> doubleValueIdsIterator = pList.getDoubleValueIdsList().iterator();
            Iterator<Integer> floatValueIdsIterator = pList.getFloatValueIdsList().iterator();
            Iterator<Integer> sint32ValueIdsIterator = pList.getSint32ValueIdsList().iterator();
            Iterator<Integer> sint64ValueIdsIterator = pList.getSint64ValueIdsList().iterator();
            Iterator<Boolean> boolValuesIterator = pList.getBoolValuesList().iterator();
            Iterator<Integer> stringValueIdsIterator = pList.getStringValueIdsList().iterator();
            Iterator<Integer> bytesValueIdsIterator = pList.getBytesValueIdsList().iterator();
            Iterator<ProtoFeature.Map> mapValuesIterator = pList.getMapValuesList().iterator();
            Iterator<ProtoFeature.List> subListValuesIterator = pList.getSubListValuesList().iterator();

            ArrayList<Object> list = new ArrayList<>(indexes.size());

            for (Integer index : indexes) {
                Object value;
                Integer valueId;
                switch (index) {
                    case doubleValueIdsIndex:
                        valueId = doubleValueIdsIterator.next();
                        value = doubleValueMap.get(valueId);
                        break;
                    case floatValueIdsIndex:
                        valueId = floatValueIdsIterator.next();
                        value = floatValueMap.get(valueId);
                        break;
                    case sint32ValueIdsIndex:
                        valueId = sint32ValueIdsIterator.next();
                        value = sint32ValueMap.get(valueId);
                        break;
                    case sint64ValueIdsIndex:
                        valueId = sint64ValueIdsIterator.next();
                        value = sint64ValueMap.get(valueId);
                        break;
                    case boolValuesIndex:
                        value = boolValuesIterator.next();
                        break;
                    case stringValueIdsIndex:
                        valueId = stringValueIdsIterator.next();
                        value = stringValueMap.get(valueId);
                        break;
                    case bytesValueIdsIndex:
                        valueId = bytesValueIdsIterator.next();
                        value = bytesValueMap.get(valueId);
                        break;
                    case mapValuesIndex:
                        ProtoFeature.Map pMap = mapValuesIterator.next();
                        value = parseMap(pMap);
                        break;
                    case subListValuesIndex:
                        ProtoFeature.List subList = subListValuesIterator.next();
                        value = parseList(subList);
                        break;
                    default:
                        throw new RuntimeException("未知index类型 " + index);
                }
                list.add(value);
            }
            return list;
        }

        public @NotNull Map<String, Object> parseProperties(ProtoFeature.@NotNull Map pProperties) {
            return parseMap(pProperties);
        }
    }
}
