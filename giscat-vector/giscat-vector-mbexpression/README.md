# giscat-vector-mbexpression

[Mapbox GL expression](https://docs.mapbox.com/mapbox-gl-js/style-spec/expressions) 的 Java 实现，用于**数据过滤**等场景。
仅实现了与要素筛选相关的 lookup / decision / string / types 类型，并增加了 spatial 类型用于计算空间关系。

# install

```xml
<dependency>
    <groupId>org.wowtools</groupId>
    <artifactId>giscat-vector-mbexpression</artifactId>
    <version>g1.7.4</version>
</dependency>
```

# 使用

表达式是 JSON 数组字符串，对 `Feature`（jts Geometry + properties）求值：

```java
// 基本求值
ExpressionParams expressionParams = new ExpressionParams();
Expression expression = Expression.newInstance("[\"all\", [\"==\", [\"get\", \"int1\"], [\"get\", \"int1\"]]]");
Object value = expression.getValue(feature, expressionParams);

// 绑定参数：$开头的字符串字面量从params取值
// 如 ["concat", "$a", "$b"] 传入 {"$a":"hello","$b":"world"} 输出 "helloworld"
ExpressionParams params = new ExpressionParams(Map.of("$a", "hello", "$b", "world"));

// 懒加载过滤：返回只含满足条件要素的Iterator
// 空间裁剪类表达式(如bboxIntersection)返回裁剪后的Feature时，该要素也通过
Iterator<Feature> iterator = expression.filter(features.iterator(), params);
```

## 空间表达式（giscat 扩展，mapbox spec 无对应）

```java
// bbox相交则裁剪并返回新Feature，不相交返回null
Expression expression = Expression.newInstance("[\"bboxIntersection\", \"$1\"]");
Iterator<Feature> iterator = expression.filter(features.iterator(),
        new ExpressionParams(Map.of("$1", new Bbox(10.1, 10.1, 100, 100))));

// WKT几何相交裁剪
Feature feature = (Feature) expression.getValue(feature,
        Expression.newInstance("[\"geoIntersection\", \"LINESTRING(0 0,16 16)\"]"));
```

# 已实现的表达式

| 类型 | 表达式 |
|---|---|
| decision | `all` `any` `case` `match` `!` `==` `!=` `>` `>=` `<` `<=` |
| lookup | `get` `has` `at` `in` `index-of` `length` `slice` `in-map`* `nesting-get`* |
| spatial | `bboxIntersection`* `bboxIntersects`* `geoIntersection`* `geoIntersects`* |
| string | `concat` `downcase` `upcase` |
| types | `to-string` `to-int`* `to-double`* `to-number` |

\* 为 giscat 扩展（mapbox 无对应）：`in-map` 是 `in` 的 Set 优化版；`nesting-get` 逐层取嵌套 Map 属性；
`to-int`/`to-double` 因 Java 区分 int/double 而从 mapbox 的 `to-number` 拆出。

# 未实现

- 比较表达式的 4 参 collator 形式（抛 `UnsupportedOperationException`）
- math 类型
- `has` 的 2 参 object 形式

完整的示例请参阅[测试用例](src/test/java/org/wowtools/giscat/vector/mbexpression/ExpressionTest.java)
