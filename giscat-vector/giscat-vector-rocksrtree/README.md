# giscat-vector-rocksrtree

基于 [conversant rtree](https://github.com/conversant/rtree) 和 [RocksDB](https://github.com/facebook/rocksdb) 构建的**磁盘持久化 R 树**：树节点序列化后存 RocksDB，支持范围查询与最近邻查询，数据量可远超内存。

# install

```xml
<dependency>
    <groupId>org.wowtools</groupId>
    <artifactId>giscat-vector-rocksrtree</artifactId>
    <version>g1.7.4</version>
</dependency>
```

# 原理

- 每个树节点（Branch/Leaf）是一条 RocksDB 记录：key 为节点 id（`"L1"`/`"B1"`...），value 为节点序列化的 protobuf 字节（[RocksRtree.proto](src/main/resources/RocksRtree.proto)）
- 树元信息（根节点 id、mMin、mMax）存于 key `"T"`
- 叶子节点中，要素的外接矩形（`entryRects`）与要素本体（`entries`，经 `ProtoFeatureConverter` 序列化的 FeatureCollection）分开存储、按数组下标对齐
- 节点支持任意 N 维（`PointNd`/`RectNd`），默认取 geometry 的 2D bbox，可通过 `TreeBuilderConfig.featureRectNdFunction` 自定义
- 两级节点缓存（builder 级 LRU + 事务级），未命中才读 RocksDB

# 使用

## 构建与插入

```java
TreeBuilder builder = new TreeBuilder(dir, null); // dir: RocksDB磁盘目录, null用默认config
RTree tree = builder.getRTree();

TreeTransaction tx = builder.newTx();
for (int i = 0; i < num; i++) {
    Point point = geometryFactory.createPoint(new Coordinate(i, i));
    tree.add(new Feature(point), tx);
    if (i % 2000 == 0) { // 批量提交
        tx.commit();
        tx.close();
        tx = builder.newTx();
    }
}
tx.commit();
builder.close();
```

## 范围查询

```java
TreeBuilder builder = new TreeBuilder(dir, null);
RTree tree = builder.getRTree();
RectNd rect = new RectNd(new double[]{1.9, 1.9}, new double[]{8.1, 8.1});

try (TreeTransaction tx = builder.newTx()) {
    Iterator<Feature> it = tree.contains(rect, tx);   // 被rect完全覆盖的要素
    // Iterator<Feature> it = tree.intersects(rect, tx); // 与rect相交的要素
    // ...
}
```

## 最近邻查询

`NearestNeighbour` 是抽象类，子类实现 `getDist(Feature)` 定义距离公式：

```java
class PointNearestNeighbour extends NearestNeighbour {
    private final double x, y;

    public PointNearestNeighbour(@NotNull PointNd pointNd, int maxHits, @Nullable DistanceResultNodeFilter filter) {
        super(pointNd, maxHits, filter);
        x = pointNd.getCoord(0);
        y = pointNd.getCoord(1);
    }

    @Override
    protected double getDist(Feature feature) {
        Coordinate coord = feature.getGeometry().getCoordinate();
        return Math.sqrt(Math.pow(coord.x - x, 2) + Math.pow(coord.y - y, 2));
    }
}

try (TreeTransaction tx = builder.newTx()) {
    PointNd inputPoint = new PointNd(new double[]{2.8, 2.8});
    // 第3个参数filter可过滤结果，返回false忽略
    ArrayList<DistanceResult> res = tree.nearest(new PointNearestNeighbour(inputPoint, 3, null), tx);
    // res按距离升序，res.get(0).getFeature()为最近要素
}
```

# API 概览

```java
// TreeBuilder（Closeable）
public TreeBuilder(@NotNull String dir, @Nullable TreeBuilderConfig config);
public RTree getRTree();
public TreeTransaction newTx();
public void close();

// TreeBuilderConfig
public Options options;                              // RocksDB Options，null用默认
public int mMin = 16;                                // 非叶子节点最少子节点数
public int mMax = 64;                               // 非叶子节点最多子节点数
public int cacheSize = 100000;                       // 节点缓存数
public Function<Feature, RectNd> featureRectNdFunction; // feature→外接矩形，默认2D bbox

// RTree
public Iterator<Feature> contains(RectNd rect, TreeTransaction tx);
public Iterator<Feature> intersects(RectNd rect, TreeTransaction tx);
public ArrayList<DistanceResult> nearest(NearestNeighbour nearestNeighbour, TreeTransaction tx);
public void add(Feature feature, TreeTransaction tx);
public int getEntryCount(TreeTransaction tx);

// TreeTransaction（AutoCloseable）：一次读-改-写批处理单元
public void commit();    // 只能提交一次
public void rollback();
public void close();
```

# 已知限制

- 暂不支持删除/更新（equals 判断不易，后续通过 featurekey 实现）
- 完整的示例请参阅[测试用例](src/test/java/org/wowtools/giscat/vector/rocksrtreetest/Test.java)
