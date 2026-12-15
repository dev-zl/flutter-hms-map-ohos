import { hilog } from '@kit.PerformanceAnalysisKit';
import lottie, { AnimationItem } from '@ohos/lottie';
import { HmsMap } from './HmsMap';

let nextItemId = 0;

@Observed
class TerritoryItem {
  readonly key: string = 'territory-' + (++nextItemId).toString();
  readonly content: Record<string, string>;
  seen: number = 0;
  x: number = 0;
  y: number = 0;
  scale: number = 1;

  constructor(content: Record<string, string>) {
    this.content = content;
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
  @State private playing: boolean = false;
  @State private failedImage: boolean = false;
  private canvas: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));
  private player?: AnimationItem;

  private start(): void {
    this.stop();
    const content = this.item.content;
    try {
      const animation = lottie.loadAnimation({
        container: this.canvas,
        name: this.item.key,
        renderer: 'canvas',
        loop: true,
        autoplay: true,
        contentMode: 'Contain',
        frameRate: 20,
        path: content['animationAsset'],
        uri: content['animationUrl']
      });
      this.player = animation;
      animation.addEventListener('DOMLoaded', () => {
        if (this.player === animation) this.playing = true;
      });
      const failed = (): void => {
        if (this.player === animation) this.playing = false;
      };
      animation.addEventListener('data_failed', failed);
      animation.addEventListener('error', failed);
    } catch (e) {
      this.playing = false;
    }
  }

  private stop(): void {
    const previous = this.player;
    this.player = undefined;
    previous?.destroy();
  }

  aboutToDisappear(): void {
    this.stop();
  }

  build() {
    Column({ space: 3 }) {
      Stack() {
        if (!this.playing) {
          if (this.item.content['imageUrl'] && !this.failedImage) {
            Image(this.item.content['imageUrl']).width(66).height(66).objectFit(ImageFit.Contain)
              .onError(() => { this.failedImage = true; })
          } else {
            Text(this.item.content['emoji']).fontSize('40vp').maxLines(1)
          }
        }
        if (this.item.content['animationAsset'] || this.item.content['animationUrl']) {
          Canvas(this.canvas).width(66).height(66)
            .onReady(() => this.start())
        }
      }
      .width(66)
      .height(66)
      Text('● ' + this.item.content['title'])
        .constraintSize({ maxWidth: 164 })
        .fontSize('13vp').fontWeight(FontWeight.Bold).fontColor('#F4ED59')
        .lineHeight('15vp').textAlign(TextAlign.Center).maxLines(2)
        .textOverflow({ overflow: TextOverflow.Ellipsis })
        .padding({ left: 9, right: 9, top: 4, bottom: 4 })
        .backgroundColor('#F0272714')
        .border({ width: 1, color: '#F4ED59', radius: 24 })
      if (this.item.content['caption']) {
        Text(this.item.content['caption'])
          .width(164).fontSize('20vp').fontWeight(FontWeight.Bold).fontColor(Color.White)
          .lineHeight('23vp').textAlign(TextAlign.Center).maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .textShadow({ radius: 3, offsetY: 1, color: '#DF000000' })
      }
    }
    .justifyContent(FlexAlign.Center)
    .width(164).height(136)
    .position({ x: 0, y: 0 })
    .scale({ x: this.item.scale, y: this.item.scale })
    .translate({ x: this.item.x, y: this.item.y })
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
    .clip(true)
    .hitTestBehavior(HitTestMode.None)
    .onAreaChange((_: Area, area: Area) => {
      this.surface.width = Number(area.width);
      this.surface.height = Number(area.height);
      this.surface.onResize?.();
    })
  }
}

// 坐标和尺寸变化只更新可见节点的变换，不重建正在播放的动画。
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
      if (index >= labels.length || JSON.stringify(item.content) !== JSON.stringify(labels[index])) {
        this.visible.delete(index);
        this.dirty = true;
      }
    });
    this.layout = layout;
    this.labels = labels;
    this.cameraChanged();
  }

  private clear(): void {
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
      const camera = this.host.getMapController()?.getCameraPosition();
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
        let texture = this.visible.get(index);
        if (!texture) {
          texture = new TerritoryItem(this.labels[index]);
          this.visible.set(index, texture);
          changed = true;
        }
        texture.seen = this.generation;
        texture.x = x - data[0] / 2;
        texture.y = y - data[1] / 2;
        texture.scale = scale;
      }
      this.visible.forEach((item: TerritoryItem, index: number) => {
        if (item.seen !== this.generation) {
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
