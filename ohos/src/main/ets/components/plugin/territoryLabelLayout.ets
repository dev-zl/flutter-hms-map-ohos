import { map, mapCommon } from '@kit.MapKit';
import { FrameCallback, LengthMetricsUnit } from '@kit.ArkUI';
import { drawing } from '@kit.ArkGraphics2D';
import { image } from '@kit.ImageKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import lottie, { AnimationItem } from '@ohos/lottie';
import { HmsMap } from './HmsMap';

const LABEL_WIDTH = 164;
const LABEL_HEIGHT = 136;
const ICON_SIZE = 66;
const ICON_PIXELS = ICON_SIZE * 2;
const WORLD_METERS = 2 * Math.PI * 6378137;
let nextItemId = 0;

// 经纬度由 MapKit 维护，标签和领地共用同一地图帧。平移不需要重新定位标签。
class TerritoryImage {
  private readonly controller: map.MapComponentController;
  private readonly position: mapCommon.LatLng;

  private overlay?: map.ImageOverlay;
  private pixels?: image.PixelMap;
  private content?: image.PixelMap;
  private iconTop: number = 0;
  private width: number = 0;
  private height: number = 0;
  private bearing: number = 0;
  private disposed: boolean = false;
  private pending: boolean = false;
  private revision: number = 0;

  constructor(controller: map.MapComponentController, x: number, y: number) {
    this.controller = controller;
    const latitude = Math.atan(Math.sinh(-2 * Math.PI * y));
    this.position = { latitude: latitude * 180 / Math.PI, longitude: x * 360 };
  }

  resize(width: number, height: number, bearing: number): void {
    if (this.bearing !== bearing) {
      this.bearing = bearing;
      this.overlay?.setBearing(bearing);
    }
    // ImageOverlay 的尺寸单位为地图投影米，地图引擎负责纬度换算。
    const w = width * WORLD_METERS, h = height * WORLD_METERS;
    if (Math.abs(w - this.width) < w * 0.0001 && Math.abs(h - this.height) < h * 0.0001) return;
    this.width = w;
    this.height = h;
    this.overlay?.setDimensions(w, h);
  }

  // 文字和静态兜底只在内容就绪时取一次，Canvas 单独取动画帧。
  async capture(context: UIContext, key: string, iconTop: number): Promise<void> {
    if (this.disposed) return;
    const revision = ++this.revision;
    try {
      const content = await context.getComponentSnapshot().get(key, {
        scale: Math.min(1, 2 / context.vp2px(1)), waitUntilRenderFinished: true
      });
      if (this.disposed || revision !== this.revision) {
        content.release().catch(() => {});
        return;
      }
      this.content?.release().catch(() => {});
      this.content = content;
      this.iconTop = iconTop;
      this.render();
    } catch (e) {
      if (!this.disposed) hilog.warn(0, 'TerritoryLabels', `Label capture failed: ${e}`);
    }
  }

  private compose(content: image.PixelMap, icon?: image.PixelMap): image.PixelMap {
    const size = content.getImageInfoSync().size;
    const frame = image.createPixelMapSync({
      size: size, pixelFormat: image.PixelMapFormat.RGBA_8888, alphaType: image.AlphaType.PREMUL, editable: true
    });
    try {
      const canvas = new drawing.Canvas(frame);
      canvas.clear({ alpha: 0, red: 0, green: 0, blue: 0 });
      if (icon) {
        const scale = size.height / LABEL_HEIGHT;
        const top = this.iconTop * scale, side = ICON_SIZE * scale;
        const left = (size.width - side) / 2;
        canvas.drawImageRect(icon, { left: left, top: top, right: left + side, bottom: top + side },
          new drawing.SamplingOptions(drawing.FilterMode.FILTER_MODE_LINEAR));
        // 仅保留表情下方的标题和附文，避免透明处透出静态兜底。
        canvas.clipRect({ left: 0, top: top + side, right: size.width, bottom: size.height });
      }
      canvas.drawImage(content, 0, 0);
      return frame;
    } catch (error) {
      frame.release().catch(() => {});
      throw error as Error;
    }
  }

  // 上一帧尚未送到地图时直接跳帧，避免排队播放旧帧。
  canRender(): boolean {
    return !this.disposed && !!this.content && !this.pending;
  }

  async render(animation?: OffscreenCanvasRenderingContext2D): Promise<void> {
    if (!this.canRender() || !this.content) return;
    this.pending = true;
    const content = this.content;
    let frame: image.PixelMap | undefined = undefined;
    try {
      if (animation) {
        const icon = animation.getPixelMap(0, 0, ICON_PIXELS, ICON_PIXELS);
        try {
          frame = this.compose(content, icon);
        } finally {
          icon.release().catch(() => {});
        }
      } else {
        frame = this.compose(content);
      }
      if (!this.overlay) {
        const width = this.width, height = this.height, bearing = this.bearing;
        const overlay = await this.controller.addImageOverlay({
          position: this.position, anchorU: 0.5, anchorV: 0.5,
          width: width, height: height, bearing: bearing, image: frame,
          zIndex: 1, clickable: false
        });
        if (this.disposed) {
          overlay.remove();
          return;
        }
        this.overlay = overlay;
        if (bearing !== this.bearing) overlay.setBearing(this.bearing);
        if (width !== this.width || height !== this.height) overlay.setDimensions(this.width, this.height);
      } else {
        await this.overlay.setImage(frame);
      }
      if (this.disposed) return;
      this.pixels?.release().catch(() => {});
      this.pixels = frame;
      frame = undefined;
    } catch (e) {
      if (!this.disposed) hilog.warn(0, 'TerritoryLabels', `Image update failed: ${e}`);
    } finally {
      frame?.release().catch(() => {});
      this.pending = false;
      if (this.disposed) this.remove();
      else if (this.content !== content) this.render();
    }
  }

  dispose(): void {
    this.disposed = true;
    this.content?.release().catch(() => {});
    this.content = undefined;
    // 不能在 setImage 进行中移除同一覆盖物。
    if (this.pending) this.overlay?.setVisible(false);
    else this.remove();
  }

  private remove(): void {
    this.overlay?.remove();
    this.overlay = undefined;
    this.pixels?.release().catch(() => {});
    this.pixels = undefined;
  }
}

// ArkUI 的组件快照会漏掉 Lottie Canvas。离屏绘制后直接合成图像，
// 由当前地图的显示帧驱动，避免在主线程同步读取屏幕画布。
class TerritoryAnimation extends FrameCallback {
  private readonly context: UIContext;
  private readonly layer: TerritoryImage;
  private readonly canvas = new OffscreenCanvasRenderingContext2D(ICON_PIXELS, ICON_PIXELS,
    new RenderingContextSettings(true), LengthMetricsUnit.PX);
  private player?: AnimationItem;
  private startTime: number = -1;

  constructor(context: UIContext, layer: TerritoryImage) {
    super();
    this.context = context;
    this.layer = layer;
  }

  start(key: string, content: Record<string, string>): void {
    try {
      const animation = lottie.loadAnimation({
        // @ohos/lottie 2.0 的 container 类型只声明了屏幕画布，离屏画布使用相同的 2D 绘制接口。
        container: this.canvas as Object as CanvasRenderingContext2D,
        name: key,
        renderer: 'canvas',
        autoplay: false,
        contentMode: 'Contain',
        path: content['animationAsset'],
        uri: content['animationUrl']
      });
      this.player = animation;
      const failed = (): void => {
        if (this.player !== animation) return;
        this.stop();
        this.layer.render();
      };
      animation.addEventListener('data_failed', failed);
      animation.addEventListener('error', failed);
      animation.addEventListener('DOMLoaded', () => {
        if (this.player !== animation) return;
        if (!(animation.totalFrames > 0 && animation.frameRate > 0)) {
          failed();
          return;
        }
        animation.resize(ICON_PIXELS, ICON_PIXELS);
        this.context.postFrameCallback(this);
      });
    } catch (e) {
      hilog.warn(0, 'TerritoryLabels', `Lottie start failed: ${e}`);
      this.stop();
    }
  }

  onFrame(frameTimeInNano: number): void {
    const player = this.player;
    if (!player) return;
    if (this.startTime < 0) this.startTime = frameTimeInNano;
    if (this.layer.canRender()) {
      const elapsed = (frameTimeInNano - this.startTime) / 1e9;
      player.goToAndStop(elapsed * player.frameRate % player.totalFrames, true);
      if (this.player === player) this.layer.render(this.canvas);
    }
    if (this.player === player) this.context.postDelayedFrameCallback(this, 50);
  }

  stop(): void {
    const previous = this.player;
    this.player = undefined;
    previous?.destroy();
  }
}

@Observed
class TerritoryItem {
  readonly key: string = 'territory-' + (++nextItemId).toString();
  readonly content: Record<string, string>;
  readonly layer: TerritoryImage;
  readonly x: number;
  readonly y: number;
  seen: number = 0;

  constructor(content: Record<string, string>, controller: map.MapComponentController, x: number, y: number) {
    this.content = content;
    this.x = x;
    this.y = y;
    this.layer = new TerritoryImage(controller, x, y);
  }
}

@Observed
export class TerritoryLabelSurface {
  items: TerritoryItem[] = [];
  width: number = 0;
  height: number = 0;
  onResize?: () => void;
}

@Component
struct TerritoryContent {
  @ObjectLink item: TerritoryItem;
  private iconTop: number = 0;
  @State private failedImage: boolean = false;
  private emojiPlayer?: TerritoryAnimation;

  private refresh(): void {
    this.item.layer.capture(this.getUIContext(), this.item.key, this.iconTop);
  }

  aboutToAppear(): void {
    const content = this.item.content;
    if (!content['animationUrl'] && !content['animationAsset']) return;
    this.emojiPlayer = new TerritoryAnimation(this.getUIContext(), this.item.layer);
    this.emojiPlayer.start(this.item.key, content);
  }

  aboutToDisappear(): void {
    this.emojiPlayer?.stop();
    this.emojiPlayer = undefined;
  }

  build() {
    Column({ space: 3 }) {
      Stack() {
        if (this.item.content['imageUrl'] && !this.failedImage) {
          Image(this.item.content['imageUrl']).width(ICON_SIZE).height(ICON_SIZE).objectFit(ImageFit.Contain)
            .onComplete(() => this.refresh())
            .onError(() => { this.failedImage = true; })
        } else {
          Text(this.item.content['emoji']).fontSize('40vp').maxLines(1)
            .onAreaChange(() => { if (this.failedImage) this.refresh(); })
        }
      }
      .width(ICON_SIZE)
      .height(ICON_SIZE)
      .onAreaChange((_: Area, area: Area) => {
        this.iconTop = Number(area.position.y);
        this.refresh();
      })
      Text('● ' + this.item.content['title'])
        .constraintSize({ maxWidth: LABEL_WIDTH })
        .fontSize('13vp').fontWeight(FontWeight.Bold).fontColor('#F4ED59')
        .lineHeight('15vp').textAlign(TextAlign.Center).maxLines(2)
        .textOverflow({ overflow: TextOverflow.Ellipsis })
        .padding({ left: 9, right: 9, top: 4, bottom: 4 })
        .backgroundColor('#F0272714')
        .border({ width: 1, color: '#F4ED59', radius: 24 })
      if (this.item.content['caption']) {
        Text(this.item.content['caption'])
          .width(LABEL_WIDTH).fontSize('20vp').fontWeight(FontWeight.Bold).fontColor(Color.White)
          .lineHeight('23vp').textAlign(TextAlign.Center).maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .textShadow({ radius: 3, offsetY: 1, color: '#DF000000' })
      }
    }
    .justifyContent(FlexAlign.Center)
    .width(LABEL_WIDTH).height(LABEL_HEIGHT)
    .id(this.item.key)
    .hitTestBehavior(HitTestMode.None)
  }
}

@Component
export struct TerritoryLabelLayer {
  @ObjectLink surface: TerritoryLabelSurface;

  build() {
    Stack({ alignContent: Alignment.TopStart }) {
      ForEach(this.surface.items, (item: TerritoryItem) => {
        TerritoryContent({ item: item })
      }, (item: TerritoryItem) => item.key)
    }
    .width('100%').height('100%')
    // 仅供原生获取文字和静态图片。实际标签由地图引擎绘制。
    .opacity(0)
    .hitTestBehavior(HitTestMode.None)
    .onAreaChange((_: Area, area: Area) => {
      this.surface.width = Number(area.width);
      this.surface.height = Number(area.height);
      this.surface.onResize?.();
    })
  }
}

// 投影只用于筛选可见项和计算米制尺寸，不再控制屏幕位置。
export class TerritoryLabelLayout {
  private layout: Float64Array = new Float64Array(0);
  private labels: Record<string, string>[] = [];
  private readonly visible: Map<number, TerritoryItem> = new Map();
  private generation: number = 0;
  private dirty: boolean = false;
  private host: HmsMap;

  constructor(host: HmsMap) {
    this.host = host;
    host.territorySurface.onResize = () => this.cameraChanged();
  }

  replace(layout: Float64Array, labels: Record<string, string>[]): void {
    if (!layout || layout.length < 6 || layout.length !== 2 + labels.length * 4) {
      this.clear();
      return;
    }
    this.visible.forEach((item: TerritoryItem, index: number) => {
      if (index >= labels.length || item.x !== layout[2 + 4 * index] || item.y !== layout[3 + 4 * index] ||
        JSON.stringify(item.content) !== JSON.stringify(labels[index])) {
        item.layer.dispose();
        this.visible.delete(index);
        this.dirty = true;
      }
    });
    this.layout = layout;
    this.labels = labels;
    this.cameraChanged();
  }

  private clear(): void {
    this.visible.forEach((item: TerritoryItem) => item.layer.dispose());
    this.visible.clear();
    this.host.territorySurface.items = [];
    this.layout = new Float64Array(0);
    this.labels = [];
    this.dirty = false;
  }

  dispose(): void {
    this.host.territorySurface.onResize = undefined;
    this.clear();
  }

  private worldY(latitude: number): number {
    const sin = Math.sin(Math.max(-85.051129, Math.min(85.051129, latitude)) * Math.PI / 180);
    return -Math.log((1 + sin) / (1 - sin)) / (4 * Math.PI);
  }

  cameraChanged(): void {
    const data = this.layout;
    const surface = this.host.territorySurface;
    const width = surface.width, height = surface.height;
    if (data.length < 6 || width <= 0 || height <= 0) return;
    try {
      const controller = this.host.getMapController();
      if (!controller) return;
      const camera = controller.getCameraPosition();
      if (!camera || !Number.isFinite(camera.zoom)) return;
      const zoom = camera.zoom;
      // 与触点反查共用此地图的 UIContext，将 vp 转成物理像素。
      const left = width / 4;
      const cy = height / 2;
      const a = this.host.getLatLngFromTouch({ positionX: left, positionY: cy });
      const b = this.host.getLatLngFromTouch({ positionX: left * 3, positionY: cy });
      const x0 = a.longitude / 360;
      const y0 = this.worldY(a.latitude);
      let vx = b.longitude / 360 - x0;
      vx -= Math.round(vx);
      const vy = this.worldY(b.latitude) - y0;
      const length = Math.hypot(vx, vy);
      if (!(length > 0)) return;
      const pixels = 2 * left / length;
      const ux = vx / length * pixels;
      const uy = vy / length * pixels;
      // ImageOverlay 随地图转动，反向抵消相机方位，表情和文字一起保持水平。
      const bearing = (360 - (camera.bearing ?? 0)) % 360;
      this.generation++;
      let changed = this.dirty;
      for (let i = 2; i + 3 < data.length; i += 4) {
        const delta = zoom - data[i + 2];
        if (delta < 0) continue;
        let dx = data[i] - x0;
        dx -= Math.round(dx);
        const dy = data[i + 1] - y0;
        const x = left + dx * ux + dy * uy;
        const y = cy + dy * ux - dx * uy;
        const scale = Math.min(delta >= 1 ? 1 : Math.pow(2, delta - 1), data[i + 3] * pixels);
        if (!(scale > 0) || Math.abs(x - width / 2) * 2 >= width + data[0] * scale ||
          Math.abs(y - height / 2) * 2 >= height + data[1] * scale) continue;
        const index = (i - 2) / 4;
        let item = this.visible.get(index);
        if (!item) {
          item = new TerritoryItem(this.labels[index], controller, data[i], data[i + 1]);
          this.visible.set(index, item);
          changed = true;
        }
        item.seen = this.generation;
        item.layer.resize(data[0] * scale / pixels, data[1] * scale / pixels, bearing);
      }
      this.visible.forEach((item: TerritoryItem, index: number) => {
        if (item.seen !== this.generation) {
          item.layer.dispose();
          this.visible.delete(index);
          changed = true;
        }
      });
      if (changed) {
        surface.items = Array.from(this.visible.values());
        this.dirty = false;
      }
    } catch (e) {
      hilog.warn(0x0000, 'TerritoryLabels', `Projection unavailable: ${e}`);
    }
  }
}
