import { map, mapCommon } from '@kit.MapKit';
import { image } from '@kit.ImageKit';
import { fileIo as fs } from '@kit.CoreFileKit';
import { MarkerController } from './overlayControllers';

// 帧序列以目录为键。多个标记共用同一个加载任务和解码结果。
class EmojiSequence {
  directory: string;
  count: number;
  duration: number;
  pixels: number;
  frames: Array<image.PixelMap> = [];
  references: number = 0;
  loading: Promise<void> | null = null;
  constructor(directory: string, count: number, duration: number, pixels: number) {
    this.directory = directory; this.count = count; this.duration = duration; this.pixels = pixels;
  }
}
class EmojiEntry {
  owner: MarkerController;
  sequence: EmojiSequence;
  playing: boolean;
  visible: boolean;
  running: boolean = false;
  // 每个 Marker 有独立的原生动画对象，使用共享的解码帧。
  animation: map.PlayImageAnimation | null = null;
  revision: number = 0;
  get marker(): map.Marker { return this.owner.nativeMarker(); }
  constructor(owner: MarkerController, sequence: EmojiSequence, playing: boolean, visible: boolean) {
    this.owner = owner; this.sequence = sequence; this.playing = playing; this.visible = visible;
  }
}

/** 同一表情资源共享 PixelMap 帧数组，逐帧播放和地图定位由 MapKit 完成。 */
export class EmojiAnimator {
  private entries: Map<string, EmojiEntry> = new Map();
  private sequences: Map<string, EmojiSequence> = new Map();
  private controller: map.MapComponentController | null = null;
  private timer: number = -1;
  private active: boolean = true;
  private disposed: boolean = false;
  private lastError: string = '';
  private visibleCount: number = 0;

  setMap(controller: map.MapComponentController): void { this.controller = controller; }

  configure(id: string, owner: MarkerController, data: Record<string, Object>): void {
    if (this.disposed) return;
    const spec = data['emojiAnimation'] as Record<string, Object> | undefined;
    if (!spec || typeof spec['directory'] !== 'string') { this.remove(id); return; }
    const directory = spec['directory'] as string;
    const count = spec['frameCount'] as number, duration = spec['durationMs'] as number;
    const size = spec['logicalSize'] as number;
    if (!directory.startsWith('/') || !Number.isInteger(count) || count < 2 || count > 72 ||
      !Number.isFinite(duration) || duration <= 0 || !Number.isFinite(size) || size <= 0 || size > 128) {
      this.lastError = 'Invalid emoji sequence'; this.remove(id); return;
    }
    const playing = spec['playing'] !== false;
    const visible = data['visible'] !== false && owner.hasAlpha();
    const old = this.entries.get(id);
    if (old && old.owner === owner && old.sequence.directory === directory) {
      old.playing = playing; old.visible = visible;
      this.refresh(); return;
    }
    this.remove(id);
    let sequence = this.sequences.get(directory);
    if (!sequence) {
      sequence = new EmojiSequence(directory, count, duration, Math.max(1, Math.round(vp2px(size))));
      this.sequences.set(directory, sequence);
    }
    sequence.references++;
    const entry = new EmojiEntry(owner, sequence, playing, visible);
    this.entries.set(id, entry);
    // 首次引用才开始解码，同一资源后续加入的标记等待这一轮加载。
    if (!sequence.loading) sequence.loading = this.decode(sequence);
    sequence.loading.then(() => this.attach(id, entry)).catch((error: Error) => {
      if (!this.disposed) this.lastError = error.message;
    });
    // 定时器只判断视野和启停。每一帧由 MapKit 自行播放。
    if (this.timer < 0) this.timer = setInterval(() => this.refresh(), 250);
  }
  private async decode(sequence: EmojiSequence): Promise<void> {
    try {
      for (let i = 0; i < sequence.count; i++) {
        if (this.disposed || this.sequences.get(sequence.directory) !== sequence) return;
        const file = fs.openSync(sequence.directory + '/' + i + '.png', fs.OpenMode.READ_ONLY);
        try {
          // 按设备像素尺寸解码，单帧处理完成后关闭文件并释放图像源。
          const source = image.createImageSource(file.fd);
          try {
            const frame = await source.createPixelMap({
              desiredSize: { width: sequence.pixels, height: sequence.pixels },
              desiredPixelFormat: image.PixelMapFormat.RGBA_8888
            });
            if (this.disposed || this.sequences.get(sequence.directory) !== sequence) {
              await frame.release(); return;
            }
            sequence.frames.push(frame);
          } finally { await source.release(); }
        } finally { fs.closeSync(file); }
      }
    } catch (error) {
      this.lastError = String(error);
      throw new Error(this.lastError);
    }
  }
  private async attach(id: string, entry: EmojiEntry): Promise<void> {
    const sequence = entry.sequence;
    if (this.disposed || this.entries.get(id) !== entry || sequence.frames.length !== sequence.count) return;
    const animation = new map.PlayImageAnimation();
    // 资源可能在异步注册期间被删除，完成后再次检查标记是否仍有效。
    await animation.addImages(sequence.frames);
    if (this.disposed || this.entries.get(id) !== entry) return;
    animation.setDuration(sequence.duration);
    // -1 表示循环播放，由可见性和应用状态决定何时停止。
    animation.setRepeatCount(-1);
    entry.animation = animation;
    await entry.marker.setIcon(sequence.frames[0]);
    if (this.disposed || this.entries.get(id) !== entry) return;
    this.refresh();
  }
  setActive(active: boolean): void { this.active = active; this.refresh(); }
  setVisible(id: string, visible: boolean): void {
    const entry = this.entries.get(id);
    if (entry) entry.visible = visible;
  }
  refresh(): void {
    if (this.disposed) return;
    let bounds: mapCommon.LatLngBounds | undefined;
    try { bounds = this.controller?.getProjection().getVisibleRegion().bounds; } catch (_) { /* map not ready */ }
    this.visibleCount = 0;
    this.entries.forEach((entry: EmojiEntry) => {
      const p = entry.owner.getPosition();
      // 跨越 180° 经线时，经度范围分成两段，需分别判断。
      const inBounds = !bounds || (p.latitude >= bounds.southwest.latitude && p.latitude <= bounds.northeast.latitude &&
        (bounds.southwest.longitude <= bounds.northeast.longitude
          ? p.longitude >= bounds.southwest.longitude && p.longitude <= bounds.northeast.longitude
          : p.longitude >= bounds.southwest.longitude || p.longitude <= bounds.northeast.longitude));
      const visible = entry.visible && inBounds;
      if (visible) this.visibleCount++;
      const run = this.active && entry.playing && visible && entry.animation !== null;
      // 仅在启停状态变化时调用原生接口，避免定时检查时反复重启动画。
      if (run === entry.running) return;
      try {
        if (run && entry.animation) {
          entry.marker.setAnimation(entry.animation); entry.marker.startAnimation();
        } else {
          entry.marker.clearAnimation();
          if (entry.sequence.frames.length > 0) {
            entry.marker.setIcon(entry.sequence.frames[0]).catch((error: Error) => { this.lastError = error.message; });
          }
        }
        entry.running = run;
      } catch (error) { this.lastError = String(error); }
    });
  }
  remove(id: string): void {
    const entry = this.entries.get(id);
    if (!entry) return;
    this.entries.delete(id);
    try { entry.marker.clearAnimation(); } catch (_) { /* removed map */ }
    entry.revision++;
    const sequence = entry.sequence;
    sequence.references--;
    if (sequence.references === 0) {
      this.sequences.delete(sequence.directory);
      // 先解除标记的原生动画，再释放最后一组共享 PixelMap 引用。
      sequence.frames.forEach((frame: image.PixelMap) => frame.release().catch(() => {}));
      sequence.frames = [];
    }
    if (this.entries.size === 0) {
      if (this.timer >= 0) clearInterval(this.timer);
      this.timer = -1; this.visibleCount = 0;
    }
  }
  // 鸿蒙由 MapKit 换帧，因此这里统计播放中的标记数，不统计逐帧更新次数。
  stats(): Record<string, Object> {
    let frames = 0, ready = 0, bytes = 0, running = 0;
    this.sequences.forEach((s: EmojiSequence) => {
      frames += s.frames.length; bytes += s.frames.length * s.pixels * s.pixels * 4;
      if (s.frames.length === s.count) ready++;
    });
    this.entries.forEach((entry: EmojiEntry) => { if (entry.running) running++; });
    const result: Record<string, Object> = {};
    result['renderer'] = 'mapkit-play-image';
    result['markers'] = this.entries.size;
    result['visible'] = this.visibleCount;
    result['groups'] = this.sequences.size;
    result['readyGroups'] = ready;
    result['frames'] = frames;
    result['pixelBytes'] = bytes;
    result['running'] = running;
    result['active'] = this.active;
    result['lastError'] = this.lastError;
    return result;
  }
  dispose(): void {
    this.disposed = true;
    const ids: string[] = [];
    this.entries.forEach((_entry: EmojiEntry, id: string) => ids.push(id));
    ids.forEach((id: string) => this.remove(id));
    this.controller = null;
  }
}
