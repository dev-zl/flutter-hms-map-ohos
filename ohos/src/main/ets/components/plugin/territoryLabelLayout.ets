import { MethodChannel } from '@ohos/flutter_ohos';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { HmsMap } from './HmsMap';

// 使用 MapKit 的实际投影。相机不能倾斜，两次采样即可覆盖整张地图的旋转和缩放。
export class TerritoryLabelLayout {
  private layout: Float64Array = new Float64Array(0);
  private frame: Float64Array = new Float64Array(0);
  private sentEmpty: boolean = false;
  private host: HmsMap;
  private channel: MethodChannel;

  constructor(host: HmsMap, channel: MethodChannel) {
    this.host = host;
    this.channel = channel;
  }

  replace(layout: Float64Array): void {
    this.layout = layout;
    this.frame = new Float64Array(layout.length);
    this.sentEmpty = false;
    this.cameraChanged();
  }

  private worldY(latitude: number): number {
    const sin = Math.sin(Math.max(-85.051129, Math.min(85.051129, latitude)) * Math.PI / 180);
    return -Math.log((1 + sin) / (1 - sin)) / (4 * Math.PI);
  }

  cameraChanged(): void {
    const data = this.layout;
    if (data.length < 9) return;
    try {
      const zoom = this.host.getMapController()?.getCameraPosition().zoom;
      if (zoom === undefined || !Number.isFinite(zoom)) return;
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
      const frame = this.frame;
      frame[0] = data[0];
      let n = 1;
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
        frame[n++] = (i - 5) / 4;
        frame[n++] = x;
        frame[n++] = y;
        frame[n++] = scale;
      }
      if (n === 1 && this.sentEmpty) return;
      this.sentEmpty = n === 1;
      this.channel.invokeMethod('territoryLabels#frame', frame.slice(0, n));
    } catch (e) {
      hilog.warn(0x0000, 'TerritoryLabels', `Projection unavailable: ${e}`);
    }
  }
}
