import { map, mapCommon } from '@kit.MapKit';
import { LengthMetricsUnit } from '@kit.ArkUI';
import { image } from '@kit.ImageKit';
import { drawing } from '@kit.ArkGraphics2D';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Convert } from './utils/Convert';
import { AVATAR_BORDER, MarkerFrame, MarkerImage, MarkerImageCache } from './markerImages';

/** 同一地图同时播放的出现动画数量上限，超出的标记直接以终态显示。 */
export class MarkerPopLimiter {
  readonly limit: number;
  private ends: Map<map.Marker, number> = new Map();

  constructor(limit: number) {
    this.limit = limit;
  }

  tryStart(marker: map.Marker, duration: number): boolean {
    const now = Date.now();
    // 正常结束按时长回收，提前取消按 Marker 释放，不为每个头像创建计时器。
    this.ends.forEach((end: number, owner: map.Marker) => {
      if (end <= now) this.ends.delete(owner);
    });
    if (this.ends.size >= this.limit) return false;
    this.ends.set(marker, now + duration);
    return true;
  }

  release(marker: map.Marker): void {
    this.ends.delete(marker);
  }
}

/** 缩放由 MapKit 播放，只有方向、横幅或图标内容改变才重新合成。 */
export class MarkerAppearance {
  private marker: map.Marker | null = null;
  private options: Record<string, Object> = {};
  private images: MarkerImageCache;
  private pops: MarkerPopLimiter;
  private source: MarkerImage | null = null;
  private anchorX: number = 0.5;
  private anchorY: number = 1;
  private groundOffset: number = 0;
  private direction: number = -1;
  private targetDirection: number = -1;
  private autoBannerExpanded: boolean = false;
  private expansion: number = 0;
  private popAnimation: map.ScaleAnimation | null = null;
  private popPending: boolean = false;
  private popBound: boolean = false;
  private popDuration: number = 0;
  private customAnimation: boolean = false;
  private visible: boolean = false;
  private requestedVisible: boolean = false;
  private disposed: boolean = false;
  private timer: number = -1;
  private revision: number = 0;
  private rendering: boolean = false;
  private dirty: boolean = false;
  private lastFrame: MarkerFrame | null = null;
  private styleKey: string = '';
  private settledFrame: string = '';
  private bannerText: image.PixelMap | null = null;
  private allowPop: boolean = false;
  private density: number = vp2px(1);

  constructor(images: MarkerImageCache, pops: MarkerPopLimiter, marker: map.Marker | null = null) {
    this.images = images;
    this.pops = pops;
    this.marker = marker;
  }

  static enabled(data: Record<string, Object>): boolean {
    const options = data['appearance'] as Record<string, Object> | undefined;
    return options !== undefined && Convert.isFromBytesIcon(data['icon'])
      && (options['swayOnPan'] === true || options['popOnAppear'] === true
        || options['showAnchorDot'] === true || typeof options['bannerTitle'] === 'string'
        || typeof options['bannerSubtitle'] === 'string');
  }

  // 创建时直接交给 MapKit 完整终态，首次越过缩放阈值也不需要临时合成。
  async prepare(data: Record<string, Object>, opts: mapCommon.MarkerOptions,
    groundOffset: number, direction: number): Promise<void> {
    try {
      await this.configure(data, groundOffset, direction);
      if (!this.source) return;
      this.direction = direction;
      this.expansion = this.expansionTarget();
      const key = this.frameKey();
      const cached = this.source.initialFrames.get(key);
      const frame = cached ? cached.retain() : this.compose(this.source);
      if (!cached) frame.share(this.source.initialFrames, key);
      this.lastFrame = frame;
      this.settledFrame = key;
      opts.icon = frame.pixels;
      opts.anchorU = frame.anchorU;
      opts.anchorV = frame.anchorV;
    } catch (error) {
      if (this.source?.pixels) opts.icon = this.source.pixels;
      hilog.warn(0, '[MarkerAppearance]', `prepare failed: ${error}`);
    }
  }

  attach(marker: map.Marker, visible: boolean, direction: number, groundOffset: number, allowPop: boolean): void {
    this.marker = marker;
    this.setVisibility(visible, direction, groundOffset, true, allowPop);
  }

  async configure(data: Record<string, Object>, groundOffset: number, direction: number,
    allowPop: boolean = false): Promise<void> {
    const revision = ++this.revision;
    this.allowPop = allowPop;
    this.requestedVisible = data['visible'] !== false;
    this.groundOffset = groundOffset;
    this.targetDirection = direction;
    const raw = (data['icon'] as Array<Object>)[1];
    const bytes = raw instanceof Uint8Array ? raw : new Uint8Array(raw as ArrayBuffer);
    const previousTitle = this.string('bannerTitle'), previousSubtitle = this.string('bannerSubtitle');
    const options = data['appearance'] as Record<string, Object>;
    const animation = data['animation'];
    this.customAnimation = typeof animation === 'string' && animation.length > 0 && animation !== '[]';
    if (this.customAnimation || options['popOnAppear'] !== true) this.stopPop();
    if (!this.source?.sameBytes(bytes)) {
      const source = await this.images.acquire(data['icon'], bytes, this.density);
      if (this.disposed || revision !== this.revision) { this.images.release(source); return; }
      if (this.source) this.images.release(this.source);
      this.source = source;
      this.settledFrame = '';
      this.clearBannerText();
    }
    this.options = options;
    if (this.string('bannerTitle') !== previousTitle || this.string('bannerSubtitle') !== previousSubtitle) {
      this.clearBannerText();
    }
    if (this.flag('bannerManuallyControlled') || !this.requestedVisible) this.autoBannerExpanded = false;
    const anchor = data['anchor'] as Array<number>;
    this.anchorX = anchor[0]; this.anchorY = anchor[1];
    // 位置、显隐、动画时长和手动控制开关不影响图像，重复更新这些属性不使终态失效。
    this.styleKey = JSON.stringify([this.anchorX, this.anchorY, options['showAnchorDot'], options['anchorDotSize'],
      options['anchorDotColor'], options['anchorDotOffset'], options['swayOnPan'], options['maxSwayDegrees']]);
    if (this.marker) this.applyVisibility();
  }

  isVisible(): boolean { return this.visible; }

  canPop(): boolean {
    return !this.visible && !this.disposed && this.source !== null && !this.customAnimation &&
      this.flag('popOnAppear') && this.number('popDurationMs', 280) > 0;
  }

  setVisibility(visible: boolean, direction: number, groundOffset: number, syncDirection: boolean,
    allowPop: boolean): void {
    this.allowPop = allowPop;
    // 展开的横幅继续同步方向，但不能因此获得屏幕外的弹出资格。
    const target = visible && (syncDirection || this.expansionTarget() > 0) ? direction : this.targetDirection;
    if (this.visible === visible && this.requestedVisible === visible &&
        this.targetDirection === target && this.groundOffset === groundOffset) return;
    this.targetDirection = target;
    this.requestedVisible = visible;
    this.groundOffset = groundOffset;
    if (!visible) this.autoBannerExpanded = false;
    if (this.source) this.applyVisibility();
  }

  private applyVisibility(): void {
    const wasVisible = this.visible;
    if (!wasVisible && this.requestedVisible) this.popPending = this.allowPop && this.canPop();
    this.visible = this.requestedVisible;
    if (!this.visible) {
      this.stopPop();
      if (!this.expansionTarget()) this.clearBannerText();
    }
    // 重新出现时直接对齐最新的方向和展开状态，避免补播隐藏期间的过渡。
    this.animate(this.targetDirection, this.expansionTarget(), this.visible && wasVisible);
  }

  private startPop(): void {
    if (!this.popPending || !this.marker || !this.visible || this.disposed) return;
    this.popPending = false;
    const duration = this.number('popDurationMs', 280);
    if (duration <= 0 || !this.pops.tryStart(this.marker, duration)) return;
    try {
      // 动画对象由单个 Marker 复用，不与表情或调用方的自定义动画共用。
      if (!this.popAnimation) this.popAnimation = new map.ScaleAnimation(0.16, 1, 0.16, 1);
      if (this.popDuration !== duration) {
        this.popAnimation.setDuration(duration);
        this.popDuration = duration;
      }
      this.marker.setAnimation(this.popAnimation);
      this.popBound = true;
      this.marker.startAnimation();
    } catch (error) {
      this.stopPop();
      hilog.warn(0, '[MarkerAppearance]', `pop failed: ${error}`);
    }
  }

  stopPop(): void {
    this.popPending = false;
    if (this.marker) this.pops.release(this.marker);
    if (!this.popBound) return;
    this.popBound = false;
    try { this.marker?.clearAnimation(); } catch (_) { /* Marker 已被移除 */ }
  }

  setGroundOffset(value: number): void {
    if (value === this.groundOffset) return;
    this.groundOffset = value;
    this.requestRender();
  }
  pan(direction: number, animated: boolean = true): void {
    if (direction === this.targetDirection) return;
    this.targetDirection = direction;
    this.animate(direction, this.expansionTarget(), this.visible && animated);
  }
  setAutoBannerExpanded(expanded: boolean): void {
    if (this.flag('bannerManuallyControlled') || this.autoBannerExpanded === expanded) return;
    this.autoBannerExpanded = expanded;
    this.animate(this.targetDirection, this.expansionTarget(), this.visible);
  }
  dispose(): void {
    this.disposed = true; this.revision++;
    this.stopPop();
    if (this.timer >= 0) clearInterval(this.timer);
    this.timer = -1;
    this.clearBannerText();
    if (this.source) this.images.release(this.source);
    this.source = null;
    this.lastFrame?.release(); this.lastFrame = null;
  }
  private flag(key: string): boolean { return this.options[key] === true; }
  private number(key: string, fallback: number): number { return typeof this.options[key] === 'number' ? this.options[key] as number : fallback; }
  private string(key: string): string {
    return typeof this.options[key] === 'string' ? (this.options[key] as string).trim() : '';
  }
  private hasText(): boolean { return this.string('bannerTitle').length > 0 || this.string('bannerSubtitle').length > 0; }
  private expansionTarget(): number {
    return (this.flag('bannerExpanded') || this.autoBannerExpanded) && this.hasText() ? 1 : 0;
  }
  private brush(color: number): drawing.Brush {
    const brush = new drawing.Brush();
    brush.setColor({ alpha: color >>> 24, red: (color >>> 16) & 255,
      green: (color >>> 8) & 255, blue: color & 255 });
    brush.setAntiAlias(true);
    return brush;
  }
  private animate(toDirection: number, toExpansion: number, animated: boolean): void {
    if (this.timer >= 0) clearInterval(this.timer);
    this.timer = -1;
    if (!animated || (this.direction === toDirection && this.expansion === toExpansion)) {
      this.direction = toDirection;
      this.expansion = toExpansion;
      this.requestRender();
      return;
    }
    // 换向和横幅收放沿用原来的逐帧绘制，不叠加出现时的缩放动画。
    this.stopPop();
    const fromDirection = this.direction, fromExpansion = this.expansion;
    const start = Date.now();
    this.timer = setInterval(() => {
      const progress = Math.min(1, (Date.now() - start) / 450);
      const t = 0.5 - 0.5 * Math.cos(Math.PI * progress);
      this.direction = fromDirection + (toDirection - fromDirection) * t;
      this.expansion = fromExpansion + (toExpansion - fromExpansion) * t;
      if (progress === 1) {
        clearInterval(this.timer); this.timer = -1;
        this.direction = toDirection; this.expansion = toExpansion;
      }
      this.requestRender();
    }, 32);
  }

  private frameKey(): string {
    const banner = this.expansion > 0
      ? JSON.stringify([this.string('bannerTitle'), this.string('bannerSubtitle'), this.options['bannerColor']]) : '';
    return `${this.styleKey}:${this.direction}:${this.expansion}:${this.groundOffset}:${banner}`;
  }

  private requestRender(): void {
    if (!this.visible || this.disposed || !this.source || !this.marker) return;
    if (this.rendering) { this.dirty = true; return; }
    const key = this.timer < 0 ? this.frameKey() : '';
    if (key && key === this.settledFrame && this.lastFrame) {
      this.startPop();
      return;
    }
    this.rendering = true;
    this.render(this.marker, this.source, key).catch((error: Error) => {
      if (!this.disposed) hilog.warn(0, '[MarkerAppearance]', `render failed: ${error.message}`);
    }).finally(() => {
      this.rendering = false;
      if (this.dirty) { this.dirty = false; this.requestRender(); }
      else this.startPop();
    });
  }

  private fit(context: OffscreenCanvasRenderingContext2D, value: string, width: number): string {
    if (context.measureText(value).width <= width) return value;
    let result = value;
    while (result.length > 0 && context.measureText(result + '…').width > width) result = result.slice(0, -1);
    return result + '…';
  }
  private textWidth(context: OffscreenCanvasRenderingContext2D, value: string, fontSize: number): number {
    let estimated = 0;
    for (const character of value) {
      estimated += character.charCodeAt(0) < 128 ? fontSize * 0.55 : fontSize;
    }
    const measured = context.measureText(value).width;
    return Number.isFinite(measured) ? Math.max(measured, estimated) : estimated;
  }
  private wrapText(context: OffscreenCanvasRenderingContext2D, value: string,
    width: number, fontSize: number): string[] {
    if (this.textWidth(context, value, fontSize) <= width) return [value];
    let split = 0;
    for (const character of value) {
      if (this.textWidth(context, value.slice(0, split + character.length), fontSize) > width) break;
      split += character.length;
    }
    const wordBreak = value.lastIndexOf(' ', split);
    if (wordBreak > split / 2) split = wordBreak;
    const remainder = value.slice(split).trim();
    if (this.textWidth(context, remainder, fontSize) <= width) {
      return [value.slice(0, split).trim(), remainder];
    }
    let second = '';
    for (const character of remainder) {
      if (this.textWidth(context, second + character + '…', fontSize) > width) break;
      second += character;
    }
    return [value.slice(0, split).trim(), second + '…'];
  }
  private clearBannerText(): void {
    this.bannerText?.release().catch(() => {});
    this.bannerText = null;
  }

  // 只在文案首次展开时排版，缩放、换向和显隐动画复用同一张透明文字图。
  private textImage(textW: number, h: number): image.PixelMap {
    if (this.bannerText) return this.bannerText;
    const title = this.string('bannerTitle').toUpperCase(), subtitle = this.string('bannerSubtitle');
    const width = Math.ceil(textW * this.density), height = Math.ceil(h * this.density);
    const context = new OffscreenCanvasRenderingContext2D(width, height, new RenderingContextSettings(true), LengthMetricsUnit.PX);
    context.scale(this.density, this.density);
    const singleText = (title.length > 0) !== (subtitle.length > 0);
    context.font = 'bold 11px sans-serif';
    const titleLines: string[] = title.length === 0 ? []
      : singleText ? this.wrapText(context, title, textW, 11) : [this.fit(context, title, textW)];
    context.font = '13px sans-serif';
    const subtitleLines: string[] = subtitle.length === 0 ? []
      : singleText ? this.wrapText(context, subtitle, textW, 13) : [this.fit(context, subtitle, textW)];
    const textH = titleLines.length * 14 + subtitleLines.length * 16
      + (titleLines.length + subtitleLines.length > 1 ? 2 : 0);
    let textY = (h - textH) / 2;
    context.fillStyle = '#FFFFFF';
    context.font = 'bold 11px sans-serif';
    for (const line of titleLines) {
      context.fillText(line, 0, textY + 11);
      textY += 14 + (titleLines.length + subtitleLines.length > 1 ? 2 : 0);
    }
    context.font = '13px sans-serif';
    for (const line of subtitleLines) {
      context.fillText(line, 0, textY + 13);
      textY += 16 + (subtitleLines.length > 1 ? 2 : 0);
    }
    this.bannerText = context.getPixelMap(0, 0, width, height);
    return this.bannerText;
  }

  private compose(source: MarkerImage): MarkerFrame {
    const icon = source.pixels;
    if (!icon) throw new Error('Missing marker image');
    const w = source.width, h = source.height;
    const dot = this.flag('showAnchorDot') && typeof this.options['anchorDotColor'] === 'number';
    const dotSize = this.number('anchorDotSize', 8);
    const offset = this.options['anchorDotOffset'] as Array<number>;
    const ox = dot ? offset[0] : 0, oy = dot ? offset[1] : 0;
    // 中点开关同时控制左右偏移；保留旧标记的 swayOnPan 行为。
    const sway = this.flag('swayOnPan') || this.flag('showAnchorDot');
    const shiftAmplitude = sway
      ? (dot ? w * 0.46 : Math.max(8, this.number('maxSwayDegrees', 24) * 0.55)) : 0;
    const shift = this.direction * shiftAmplitude;
    const textW = 100;
    const extension = this.hasText() ? 6 + textW + 12 : 0;
    const capsuleH = h;
    const contentLeft = source.bounds.left / this.density;
    const contentTop = source.bounds.top / this.density;
    const contentWidth = (source.bounds.right - source.bounds.left) / this.density;
    const contentHeight = (source.bounds.bottom - source.bounds.top) / this.density;
    const markerRadius = Math.min(contentWidth, contentHeight) / 2;
    const centerOffsetX = contentLeft + contentWidth / 2 - this.anchorX * w;
    // The social marker's visible circle sits at the bottom of its bitmap.
    const centerOffsetY = contentTop + contentHeight - markerRadius - this.anchorY * h;
    // Match iOS's fixed-height horizontal switch. Lift both composed elements
    // by half a middle-dot diameter to leave a clear gap above the mass point.
    const markerTravel = shiftAmplitude;
    const leftTravelExtra = dot && sway ? dotSize * 0.2 : 0;
    const verticalLift = dotSize / 2;
    const centerX = dot ? this.direction * markerTravel + Math.min(0, this.direction) * leftTravelExtra - ox
      : shift + centerOffsetX;
    const centerY = dot ? -markerRadius - oy - verticalLift : centerOffsetY;
    const markerX = centerX - centerOffsetX;
    const markerY = centerY - centerOffsetY;
    const left = markerX - w * this.anchorX;
    const top = markerY - h * this.anchorY;
    const visibleLeft = left + contentLeft;
    const visibleRight = visibleLeft + contentWidth;

    const dotY = -dotSize / 3 - verticalLift + 4 / this.density;
    const lineFraction = (this.groundOffset - dotY) / (this.groundOffset - centerY);
    const dotX = centerX * lineFraction;
    const rightWeight = (1 + this.direction) / 2;
    // A full-height end cap needs a full-height starting circle behind the avatar.
    const startCenter = visibleLeft + contentWidth / 2;
    const startLeft = startCenter - capsuleH / 2;
    const startRight = startCenter + capsuleH / 2;
    const finalLeft = rightWeight * visibleLeft + (1 - rightWeight) * (left - 4 - extension);
    const finalRight = rightWeight * (left + w + 4 + extension) + (1 - rightWeight) * visibleRight;
    const bannerLeft = startLeft + (finalLeft - startLeft) * this.expansion;
    const bannerRight = startRight + (finalRight - startRight) * this.expansion;
    const bannerTop = top + (h - capsuleH) / 2;
    // Keep texture dimensions and anchor stable throughout each transition.
    const expanded = this.expansion > 0 || this.expansionTarget() > 0;
    const extra = expanded ? extension + 4 : 0;
    const endpointCenterLeft = dot ? -markerTravel - leftTravelExtra - ox : -shiftAmplitude + centerOffsetX;
    const endpointCenterRight = dot ? markerTravel - ox : shiftAmplitude + centerOffsetX;
    const endpointMarkerLeft = endpointCenterLeft - centerOffsetX - w * this.anchorX;
    const endpointMarkerRight = endpointCenterRight - centerOffsetX - w * this.anchorX;
    const endpointDotLeft = endpointCenterLeft * lineFraction;
    const endpointDotRight = endpointCenterRight * lineFraction;
    const margin = 2 + (dot ? dotSize / 2 : 0);
    const minX = Math.min(0, endpointMarkerLeft - extra, dot ? endpointDotLeft - dotSize / 2 : 0) - margin;
    const maxX = Math.max(0, endpointMarkerRight + w + extra, dot ? endpointDotRight + dotSize / 2 : 0) + margin;
    const minY = Math.min(0, top, expanded ? bannerTop : top, dot ? dotY - dotSize / 2 : 0) - 2;
    const maxY = Math.max(0, top + h, expanded ? bannerTop + capsuleH : top + h, dot ? dotY + dotSize / 2 : 0) + 2;
    const pixelW = Math.ceil((maxX - minX) * this.density), pixelH = Math.ceil((maxY - minY) * this.density);
    // 每帧都使用独立位图，不覆写已提交给 MapKit 的图像。
    const frame = new MarkerFrame(pixelW, pixelH);
    try {
      const canvas = new drawing.Canvas(frame.pixels);
      canvas.clear({ alpha: 0, red: 0, green: 0, blue: 0 });
      const density = this.density;
      const originX = -minX * density, originY = -minY * density;
      if (dot) {
        canvas.attachBrush(this.brush(this.number('anchorDotColor', 0)));
        canvas.drawCircle(originX + dotX * density, originY + dotY * density, dotSize * density / 2);
        canvas.detachBrush();
      }
      const iconX = Math.round(originX + left * density), iconY = Math.round(originY + top * density);
      const showBanner = this.expansion > 0 && this.hasText();
      if (showBanner) {
        const x = iconX + (bannerLeft - left) * density;
        const y = iconY + (bannerTop - top) * density;
        const right = iconX + (bannerRight - left) * density;
        const radius = capsuleH * density / 2;
        canvas.attachBrush(this.brush(this.number('bannerColor', 0xFFFFC200)));
        canvas.drawRoundRect(new drawing.RoundRect({ left: x, top: y, right: right, bottom: y + 2 * radius },
          radius, radius));
        canvas.detachBrush();
        const opacity = Math.max(0, Math.min(1, (this.expansion - 0.3) / 0.5));
        if (opacity > 0) {
          const textX = left + rightWeight * (w + 6) - (1 - rightWeight) * (textW + 6);
          const textBrush = this.brush(0xFFFFFFFF);
          textBrush.setAlpha(Math.round(opacity * 255));
          canvas.save();
          canvas.clipRect({ left: x, top: y, right: right, bottom: y + 2 * radius });
          canvas.attachBrush(textBrush);
          canvas.drawImage(this.textImage(textW, h), Math.round(originX + textX * density), Math.round(y));
          canvas.detachBrush();
          canvas.restore();
        }
      } else if (!expanded && !this.flag('bannerManuallyControlled')) {
        this.clearBannerText();
      }
      if (showBanner && source.bounds.roundAvatar) {
        // 横幅已经包含外圈，避免重复叠加头像边框导致接缝处突起。
        const inset = AVATAR_BORDER * density;
        const side = w * density - 2 * inset;
        const x = iconX + inset, y = iconY + inset;
        canvas.clipRoundRect(new drawing.RoundRect({ left: x, top: y, right: x + side, bottom: y + side },
          side / 2, side / 2), drawing.ClipOp.INTERSECT, true);
      }
      canvas.drawImage(icon, iconX, iconY);
      const anchorBiasX = dot ? markerRadius * 0.4 : 0;
      frame.anchorU = (-minX + anchorBiasX) * density / pixelW;
      frame.anchorV = -minY * density / pixelH;
      return frame;
    } catch (error) { frame.release(); throw new Error(String(error)); }
  }

  private async render(marker: map.Marker, source: MarkerImage, key: string): Promise<void> {
    const frame = this.compose(source);
    try {
      await marker.setIcon(frame.pixels);
      if (this.disposed) { await frame.release(); return; }
      marker.setMarkerAnchor(frame.anchorU, frame.anchorV);
      this.settledFrame = source === this.source ? key : '';
      const old = this.lastFrame;
      this.lastFrame = frame;
      if (old) await old.release();
    } catch (error) { await frame.release(); throw new Error(String(error)); }
  }
}
