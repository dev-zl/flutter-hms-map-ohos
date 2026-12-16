import { image } from '@kit.ImageKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Convert } from './utils/Convert';

// 与 MapAvatarImages.paint 的圆形头像边框一致，单位为 vp。
export const AVATAR_BORDER = 3;

export interface ContentBounds {
  left: number;
  top: number;
  right: number;
  bottom: number;
  roundAvatar: boolean;
}

// 仅共享初次创建时相同的静态图。交给 MapKit 的像素始终只读。
export class MarkerFrame {
  private users: number = 1;
  private cache: Map<string, MarkerFrame> | null = null;
  private key: string = '';
  readonly pixels: image.PixelMap;
  anchorU: number = 0;
  anchorV: number = 0;

  constructor(width: number, height: number) {
    this.pixels = image.createPixelMapSync({
      size: { width: width, height: height },
      pixelFormat: image.PixelMapFormat.RGBA_8888,
      alphaType: image.AlphaType.PREMUL,
      editable: true
    });
  }

  share(cache: Map<string, MarkerFrame>, key: string): void {
    this.cache = cache;
    this.key = key;
    cache.set(key, this);
  }

  retain(): MarkerFrame { this.users++; return this; }

  async release(): Promise<void> {
    if (--this.users > 0) return;
    this.cache?.delete(this.key);
    await this.pixels.release().catch(() => {});
  }
}

// 每个地图实例共享源图和仍在显示的终态。先按长度查找，再逐字节确认，避免误用别的头像。
export class MarkerImageCache {
  private buckets: Map<number, MarkerImage[]> = new Map();

  async acquire(iconData: Object, bytes: Uint8Array, density: number): Promise<MarkerImage> {
    let bucket = this.buckets.get(bytes.length);
    if (!bucket) {
      bucket = [];
      this.buckets.set(bytes.length, bucket);
    }
    let source = bucket.find((item: MarkerImage) => item.density === density && item.sameBytes(bytes));
    if (!source) {
      source = new MarkerImage(iconData, bytes, density);
      bucket.push(source);
    }
    // 在等待解码前计数，同时添加相同头像时只创建一个解码任务。
    source.users++;
    try {
      await source.ready;
      return source;
    } catch (error) {
      this.release(source);
      throw new Error(String(error));
    }
  }

  release(source: MarkerImage): void {
    if (--source.users > 0) return;
    const bucket = this.buckets.get(source.bytes.length);
    if (bucket) {
      bucket.splice(bucket.indexOf(source), 1);
      if (!bucket.length) this.buckets.delete(source.bytes.length);
    }
    source.pixels?.release().catch(() => {});
  }
}

export class MarkerImage {
  readonly bytes: Uint8Array;
  readonly density: number;
  readonly ready: Promise<void>;
  readonly initialFrames: Map<string, MarkerFrame> = new Map();
  users: number = 0;
  pixels: image.PixelMap | null = null;
  width: number = 0;
  height: number = 0;
  bounds: ContentBounds = { left: 0, top: 0, right: 0, bottom: 0, roundAvatar: false };

  constructor(iconData: Object, bytes: Uint8Array, density: number) {
    this.bytes = bytes;
    this.density = density;
    this.ready = this.decode(iconData);
  }

  private async decode(iconData: Object): Promise<void> {
    const icon = await Convert.fromBytesToPixelMap(iconData);
    if (!icon) throw new Error('Invalid marker icon');
    this.pixels = icon;
    const info = await icon.getImageInfo();
    this.width = info.size.width / this.density;
    this.height = info.size.height / this.density;
    try {
      this.bounds = await this.readContentBounds(icon, info);
    } catch (error) {
      this.bounds = { left: 0, top: 0, right: info.size.width, bottom: info.size.height, roundAvatar: false };
      hilog.warn(0, '[MarkerAppearance]', `read bounds failed: ${error}`);
    }
  }

  sameBytes(bytes: Uint8Array): boolean {
    if (this.bytes.length !== bytes.length) return false;
    for (let i = 0; i < bytes.length; i++) { if (this.bytes[i] !== bytes[i]) return false; }
    return true;
  }
  private async readContentBounds(pixelMap: image.PixelMap, info: image.ImageInfo): Promise<ContentBounds> {
    const width = info.size.width, height = info.size.height;
    if (info.pixelFormat !== image.PixelMapFormat.RGBA_8888 &&
      info.pixelFormat !== image.PixelMapFormat.BGRA_8888 &&
      info.pixelFormat !== image.PixelMapFormat.ARGB_8888) {
      return { left: 0, top: 0, right: width, bottom: height, roundAvatar: false };
    }
    const buffer = new ArrayBuffer(pixelMap.getPixelBytesNumber());
    await pixelMap.readPixelsToBuffer(buffer);
    const pixels = new Uint8Array(buffer);
    const stride = pixelMap.getBytesNumberPerRow();
    const alphaOffset = info.pixelFormat === image.PixelMapFormat.ARGB_8888 ? 0 : 3;
    let left = width, top = height, right = -1, bottom = -1;
    for (let y = 0; y < height; y++) {
      for (let x = 0; x < width; x++) {
        if (pixels[y * stride + x * 4 + alphaOffset] <= 8) continue;
        left = Math.min(left, x); top = Math.min(top, y);
        right = Math.max(right, x); bottom = Math.max(bottom, y);
      }
    }
    if (right < left || bottom < top) {
      return { left: 0, top: 0, right: width, bottom: height, roundAvatar: false };
    }
    // 首页有方形图标和带透明留白的素材，仅合并铺满方形位图的圆头像。
    const inset = Math.floor(AVATAR_BORDER * this.density / 2);
    const mid = Math.floor(width / 2);
    const alpha = (x: number, y: number): number => pixels[y * stride + x * 4 + alphaOffset];
    const roundAvatar = width === height && width > 2 * AVATAR_BORDER * this.density &&
      left === 0 && top === 0 && right === width - 1 && bottom === height - 1 &&
      alpha(inset, inset) <= 8 && alpha(right - inset, inset) <= 8 &&
      alpha(inset, bottom - inset) <= 8 && alpha(right - inset, bottom - inset) <= 8 &&
      alpha(mid, inset) > 8 && alpha(mid, bottom - inset) > 8 &&
      alpha(inset, mid) > 8 && alpha(right - inset, mid) > 8;
    return { left: left, top: top, right: right + 1, bottom: bottom + 1, roundAvatar: roundAvatar };
  }
}
