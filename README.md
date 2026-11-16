giscat是一套简洁、快速的java gis工具集，包含如下工具：

(持续施工中)

# 矢量

## pojo

基于jts,提供了一套基础gis对象(Feature Geometry properties)的定义，及其与geojson的互转。
同时定义了一套基于protobuf的二进制压缩规范ProtoFeature，提供了比wkb、geojson更高压缩率的序列化方法，
并支持按参数开启坐标量化、字符串front-coding、zstd/DEFLATE整体压缩等压缩项。

[pojo详细说明与示例](giscat-vector/giscat-vector-pojo)

[ProtoFeature规范](giscat-vector/giscat-vector-pojo/src/main/resources/ProtoFeature.proto)

## util

一系列处理矢量数据的工具，包含坐标转换(经纬度/瓦片/UTM/Web墨卡托互转)、bbox分析、瓦片内快速裁剪等
详见[util详细说明](giscat-vector/giscat-vector-util)

## mvt

矢量瓦片(MVT)生成与解析工具
[基于springboot编写矢量瓦片服务示例](https://blog.wowtools.org/2022/04/28/2022-04-28-mapbox-gl-tutorial-8/)
详见[mvt详细说明](giscat-vector/giscat-vector-mvt)

## rocksrtree

基于conversant rtree和RocksDB构建的磁盘持久化R树，支持范围查询与最近邻查询
详见[rocksrtree详细说明](giscat-vector/giscat-vector-rocksrtree)

## mbexpression

Mapbox GL expression的Java实现，用于数据过滤等场景，并扩展了spatial空间关系类型
详见[mbexpression详细说明](giscat-vector/giscat-vector-mbexpression)

# 栅格

# license

本软件采用自定义协议，请阅读[LICENSE文件](https://github.com/codingmiao/giscat/blob/main/LICENSE)
