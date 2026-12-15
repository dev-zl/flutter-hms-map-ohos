import { MethodChannel } from '@ohos/flutter_ohos';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { HmsMap } from './HmsMap';
import { image } from '@kit.ImageKit';
import { DrawContext } from '@kit.ArkUI';
import { drawing } from '@kit.ArkGraphics2D';

class TerritoryTexture {
  pixels: image.PixelMap | null = null;
  seen: number = 0;
  x: number = 0;
  y: number = 0;
  halfWidth: number = 0;
  halfHeight: number = 0;

  remove(): void {
    this.pixels?.release().catch(() => {});
    this.pixels = null;
  }
}

// MapKit 只提供中心点的投影。标签在 ArkUI 的屏幕坐标中绘制，旋转不重建图片。
export class TerritoryLabelSurface extends DrawModifier {
  readonly visible: Map<number, TerritoryTexture> = new Map();
  viewportWidth: number = 0;
  private readonly sampling = new drawing.SamplingOptions(drawing.FilterMode.FILTER_MODE_LINEAR);

  drawFront(context: DrawContext): void {
    if (this.viewportWidth <= 0 || this.visible.size === 0) return;
    const density = context.sizeInPixel.width / this.viewportWidth;
    const canvas = context.canvas;
    this.visible.forEach((label: TerritoryTexture) => {
      if (!label.pixels) return;
      canvas.drawImageRect(label.pixels, {
        left: (label.x - label.halfWidth) * density,
        top: (label.y - label.halfHeight) * density,
        right: (label.x + label.halfWidth) * density,
        bottom: (label.y + label.halfHeight) * density
      }, this.sampling);
    });
  }
}

// 使用 MapKit 的实际投影。相机不能倾斜，两次采样即可覆盖整张地图的旋转和缩放。
export class TerritoryLabelLayout {
  private layout: Float64Array = new Float64Array(0);
  private readonly visible: Map<number, TerritoryTexture>;
  private generation: number = 0;
  private host: HmsMap;
  private channel: MethodChannel;

  constructor(host: HmsMap, channel: MethodChannel) {
    this.host = host;
    this.visible = host.territorySurface.visible;
    this.channel = channel;
  }

  replace(layout: Float64Array): void {
    this.dispose();
    if (!layout || layout.length < 9 || (layout.length - 5) % 4 !== 0) return;
    this.layout = layout;
    this.host.territorySurface.viewportWidth = layout[1];
    this.cameraChanged();
  }

  dispose(): void {
    this.visible.forEach((texture: TerritoryTexture) => texture.remove());
    if (this.visible.size > 0) {
      this.visible.clear();
      this.host.territorySurface.invalidate();
    }
    this.layout = new Float64Array(0);
  }

  async updateImage(args: Record<string, Object>): Promise<void> {
    const controller = this.host.getMapController();
    if (!controller || this.layout[0] !== (args['revision'] as number)) return;
    const texture = this.visible.get(args['index'] as number);
    const width = args['width'] as number;
    const height = args['height'] as number;
    const rgba = args['rgba'] as Uint8Array;
    if (!texture || !(rgba instanceof Uint8Array) || width <= 0 || height <= 0 ||
      width > 2048 || height > 2048 || rgba.byteLength !== width * height * 4) return;
    const bytes = rgba.byteOffset === 0 && rgba.byteLength === rgba.buffer.byteLength ?
      rgba.buffer as ArrayBuffer : rgba.slice().buffer as ArrayBuffer;
    const next = await image.createPixelMap(bytes, {
      size: { width: width, height: height },
      srcPixelFormat: image.PixelMapFormat.RGBA_8888,
      pixelFormat: image.PixelMapFormat.RGBA_8888,
      alphaType: image.AlphaType.PREMUL,
      editable: false
    });
    // 解码期间标签可能已移出屏幕，或被新版本的同序号标签替换。
    if (this.visible.get(args['index'] as number) !== texture) {
      next.release().catch(() => {});
      return;
    }
    const previous = texture.pixels;
    texture.pixels = next;
    this.host.territorySurface.invalidate();
    previous?.release().catch(() => {});
  }

  private worldY(latitude: number): number {
    const sin = Math.sin(Math.max(-85.051129, Math.min(85.051129, latitude)) * Math.PI / 180);
    return -Math.log((1 + sin) / (1 - sin)) / (4 * Math.PI);
  }

  cameraChanged(): void {
    const data = this.layout;
    if (data.length < 9) return;
    try {
      const camera = this.host.getMapController()?.getCameraPosition();
      if (!camera || !Number.isFinite(camera.zoom)) return;
      const zoom = camera.zoom;
      // 与触点反查共用此地图的 UIContext，将 vp 转成物理像素。
      const left = data[1] / 4;
      const cy = data[2] / 2;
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
      let changed = false;
      for (let i = 5; i + 3 < data.length; i += 4) {
        const delta = zoom - data[i + 2];
        if (delta < 0) continue;
        let dx = data[i] - x0;
        dx -= Math.round(dx);
        const dy = data[i + 1] - y0;
        const x = left + dx * ux + dy * uy;
        const y = cy + dy * ux - dx * uy;
        const scale = Math.min(delta >= 1 ? 1 : Math.pow(2, delta - 1), data[i + 3] * pixels);
        if (!(scale > 0) || Math.abs(x - data[1] / 2) * 2 >= data[1] + data[3] * scale ||
          Math.abs(y - data[2] / 2) * 2 >= data[2] + data[4] * scale) continue;
        const index = (i - 5) / 4;
        let texture = this.visible.get(index);
        if (!texture) {
          texture = new TerritoryTexture();
          this.visible.set(index, texture);
          changed = true;
        }
        texture.seen = this.generation;
        texture.x = x;
        texture.y = y;
        texture.halfWidth = data[3] * scale / 2;
        texture.halfHeight = data[4] * scale / 2;
      }
      this.visible.forEach((texture: TerritoryTexture, index: number) => {
        if (texture.seen !== this.generation) {
          texture.remove();
          this.visible.delete(index);
          changed = true;
        }
      });
      if (changed || this.visible.size > 0) this.host.territorySurface.invalidate();
      if (!changed) return;
      const membership = new Int32Array(this.visible.size + 1);
      membership[0] = data[0];
      let offset = 1;
      this.visible.forEach((_: TerritoryTexture, index: number) => {
        membership[offset++] = index;
      });
      this.channel.invokeMethod('territoryLabels#visible', membership);
    } catch (e) {
      hilog.warn(0x0000, 'TerritoryLabels', `Projection unavailable: ${e}`);
    }
  }
}
