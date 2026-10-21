# maps-basic `bae.a()` 缩放修改说明

修改对象是华为地图 `maps-basic-6.15.1.322` 里的混淆类 `com.huawei.hms.maps.bae`。方法名是 `a()`，没有参数，返回 `void`。

这次没有把 `scale`、`scaleW`、`scaleH` 赋成 `1f`。整个方法体被换成直接 `return`，后面的比例计算和 `Matrix.postScale` 都不再执行。图片保持传入时的宽高。

## 调用链

Marker 设置图标时会走到这个方法：

1. `com.huawei.hms.maps.provider.inhuawei.IMarkerDelegate.setIcon` 解开 bitmap。
2. `com.huawei.hms.maps.bag.a(Bitmap)` 包成 `bae`。
3. 第一次取出图片时，`bae.b()` 调用 `bae.a()`。

`com.huawei.hms.maps.bda.a(Bitmap)` 里有一份相同的 512 缩放，它只处理华为 logo，这次没有改。

## 修改前

任一边超过 512px 时，按 `Math.min(512 / width, 512 / height)` 把整张图等比缩小，宽和高使用同一个比例。

```java
public final void a() {
    int width = bitmap.getWidth();
    int height = bitmap.getHeight();
    if (width <= 512f && height <= 512f) {
        return;
    }
    float scaleW = 1f;
    float scaleH = 1f;
    if (width > 512f) {
        scaleW = 512f / width;
    }
    if (height > 512f) {
        scaleH = 512f / height;
    }
    float scale = Math.min(scaleW, scaleH);
    Matrix matrix = new Matrix();
    matrix.postScale(scale, scale);
    bitmap = Bitmap.createBitmap(bitmap, 0, 0, width, height, matrix, true);
}
```

例如横幅宽 950px、高 200px 时，`scaleW = 512 / 950 ≈ 0.54`，`scaleH = 1`，最终 `scale ≈ 0.54`。宽和高一起变成原来的约 0.54 倍。

## 修改后

```java
public final void a() {
    return;
}
```

对应字节码是：

```text
public final void a();
  Code:
     0: return
```

宽或高超过 512px 时也不再缩小。950px 宽的横幅会按 950px 绘制，高度保持原图高度。

## 改了哪些文件

| 位置 | 改动 |
| --- | --- |
| `android/libs/maps-basic-6.15.1.322.aar` | 由官方 `maps-basic-6.15.1.322.aar` 重新打包。只替换了 `classes.jar` 里的 `com/huawei/hms/maps/bae.class`，`a()` 改为直接返回。jni、资源和其余 class 保持原包内容。 |
| `android/build.gradle` | 不再依赖 Maven 坐标 `com.huawei.hms:maps-basic:6.15.1.322`，改为 `implementation(name: 'maps-basic-6.15.1.322', ext: 'aar')`。本地 aar 没有 pom，原包的传递依赖已在同文件里单独声明。 |
| `app/android/build.gradle` | 在 `allprojects.repositories` 增加 `flatDir { dirs "${project(':huawei_map_ohos').projectDir}/libs" }`。App 解析插件依赖时才能找到这个本地包。 |

官方包仍在本机 Gradle 缓存中，工程不再引用它：

`~/.gradle/caches/modules-2/files-2.1/com.huawei.hms/maps-basic/6.15.1.322/.../maps-basic-6.15.1.322.aar`

## 影响范围

会受影响的是所有经过 `bae.b()` 取出的 Marker 图标，包括地图业务标记和 `MarkerBanner` 画出的横幅。这些 bitmap 不再因为一边超过 512px 被整张缩小。

不受影响的部分：

- `com.huawei.hms:maps:6.15.1.322` 仍使用 Maven 上的原包。
- 华为 logo 用的 `bda.a(Bitmap)` 仍会按 512px 缩小。
- `MarkerBanner.java` 里的横幅绘制没有因为这次改包而改逻辑。横幅最终屏幕尺寸不再被 `bae.a()` 压低。
