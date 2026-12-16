import { MarkerAppearance, MarkerPopLimiter } from './markerAppearance';
import { MarkerImageCache } from './markerImages';
import { MarkerZoomIndex } from './markerZoomIndex';
/*
 * Copyright 2020-2024. Huawei Technologies Co., Ltd. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License")
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { MethodChannel, MethodCall, MethodResult, MethodCallHandler } from '@ohos/flutter_ohos';
import { map, mapCommon } from '@kit.MapKit';
import { image } from '@kit.ImageKit';
import { common } from '@kit.AbilityKit';
import { deviceInfo } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

import { Method } from './constants/Method';
import { Param } from './constants/Param';
import { Convert } from './utils/Convert';
import { EmojiAnimator } from './emojiAnimator';
import {
  MarkerController,
  PolylineController,
  PolygonController,
  CircleController,
  GroundOverlayController,
  TileOverlayController,
  HeatMapController
} from './overlayControllers';

const TAG: string = '[MapUtils]';
// The device API level cannot change while the process is running. Resolve it
// once when the module is loaded instead of querying deviceInfo for every add.
const SDK_API_VERSION: number = deviceInfo.sdkApiVersion;

interface MassPointGroup {
  screenRadius: number;
  color: number;
  items: Array<mapCommon.MassPointItem>;
}

enum MarkerRange { Outside, Margin, Inside }

// 每份视野只计算一次边距。边缘头像仍同步方向，只有中心坐标在视野内才播放弹出。
class MarkerViewport {
  private readonly bounds?: mapCommon.LatLngBounds;
  private readonly dx: number = 0;
  private readonly dy: number = 0;

  constructor(bounds?: mapCommon.LatLngBounds) {
    this.bounds = bounds;
    if (!bounds) return;
    const sw = bounds.southwest, ne = bounds.northeast;
    this.dx = (ne.longitude - sw.longitude) * 0.08;
    this.dy = (ne.latitude - sw.latitude) * 0.06;
  }

  range(position: mapCommon.LatLng): MarkerRange {
    if (!this.bounds) return MarkerRange.Margin;
    const sw = this.bounds.southwest, ne = this.bounds.northeast;
    if (this.dx <= 0 || this.dy <= 0 || sw.longitude - this.dx < -180 || ne.longitude + this.dx > 180) {
      // 跨日期变更线时保留原来的方向同步行为，经度包含关系交给 MapKit。
      return map.LatLngBoundsUtils.contains(this.bounds, position) ? MarkerRange.Inside : MarkerRange.Margin;
    }
    const x = Math.max(sw.longitude - position.longitude, position.longitude - ne.longitude);
    const y = Math.max(sw.latitude - position.latitude, position.latitude - ne.latitude);
    if (x <= 0 && y <= 0) return MarkerRange.Inside;
    return x <= this.dx && y <= this.dy ? MarkerRange.Margin : MarkerRange.Outside;
  }
}

// 只在放大跨过阈值时创建。先保留至多 limit 个候选，超过上限则整批直接显示。
class MarkerPopBatch {
  readonly viewport: MarkerViewport;
  readonly candidates: MarkerController[] = [];
  overflow: boolean = false;

  constructor(viewport: MarkerViewport) { this.viewport = viewport; }
}

/** Looks up a Flutter asset's path inside the host hap. */
export type AssetPathResolver = (assetName: string, packageName?: string) => string;

function describeIcon(iconData: Object | undefined | null): string {
  if (iconData === undefined || iconData === null) return 'none';
  if (!Array.isArray(iconData)) return typeof iconData;
  const arr = iconData as Array<Object>;
  const type = String(arr[0] ?? 'unknown');
  if (type === Param.FROM_BYTES) {
    const bytes = arr[1];
    if (bytes instanceof Uint8Array) return `${type}(length=${bytes.byteLength})`;
    if (bytes instanceof ArrayBuffer) return `${type}(length=${bytes.byteLength})`;
    return `${type}(bytesType=${typeof bytes})`;
  }
  if (type === Param.FROM_ASSET || type === Param.FROM_ASSET_IMAGE) {
    return `${type}(asset=${String(arr[1] ?? '')})`;
  }
  return type;
}

function describeTileProvider(provider: Object | undefined | null): string {
  if (provider === undefined || provider === null) return 'none';
  if (Array.isArray(provider)) return `List<Tile>(count=${(provider as Array<Object>).length})`;
  if (typeof provider !== 'object') return typeof provider;
  const rec = provider as Record<string, Object>;
  if (rec[Param.URI] !== undefined) return `UrlTile(uri=${String(rec[Param.URI])})`;
  if (rec[Param.IMAGE_DATA] !== undefined && rec[Param.ZOOM] !== undefined) return 'RepetitiveTile';
  return `Object(keys=${Object.keys(rec).join(',')})`;
}

function describeTileOverlay(data: Record<string, Object>): string {
  return `id=${String(data[Param.TILE_OVERLAY_ID] ?? '')} ` +
    `provider=${describeTileProvider(data[Param.TILE_PROVIDER])} ` +
    `fadeIn=${String(data[Param.FADE_IN] ?? '')} ` +
    `visible=${String(data[Param.VISIBLE] ?? '')} ` +
    `zIndex=${String(data[Param.Z_INDEX] ?? '')} ` +
    `transparency=${String(data[Param.TRANSPARENCY] ?? '')}`;
}

export class MapUtils implements MethodCallHandler {
  readonly emojiAnimator: EmojiAnimator = new EmojiAnimator();
  private methodChannel: MethodChannel | null = null;

  private markerImages: MarkerImageCache = new MarkerImageCache();
  private markerPops: MarkerPopLimiter = new MarkerPopLimiter(12);
  private markerViewport?: MarkerViewport;
  private viewportTime: number = 0;
  private markerControllers: Map<string, MarkerController> = new Map();
  private markerZoom = new MarkerZoomIndex();
  private markerWrites: Promise<void> = Promise.resolve();
  private markerPanDirection: number = -1;
  // 网格只随坐标、换向能力和增删变化。缩放只更新可见状态，不反复移出和插入。
  private readonly panCellSize: number = 0.02;
  private panCells: Map<string, Map<string, MarkerController>> = new Map();
  private panCellById: Map<string, string> = new Map();
  private autoBannerQueue: Array<string> = [];
  private autoBannerBatch: Array<string> = [];
  private autoBannerCursor: number = 0;
  private autoBannerStartTimer: number = -1;
  private autoBannerBatchTimer: number = -1;
  private markerGroundOffsets: Map<string, number> = new Map();

  setMarkerPanDirection(direction: number): void {
    if (direction === this.markerPanDirection) return;
    this.markerPanDirection = direction;
    this.refreshVisiblePanMarkers(true);
  }
  refreshVisiblePanMarkers(animated: boolean = false): void {
    // 相机停止时用非动画方式同步新进入视野的标记。
    if (this.panCells.size === 0) return;
    const bounds = this.mapController?.getProjection().getVisibleRegion().bounds;
    if (!bounds) return;
    for (const id of this.visiblePanMarkerIds(bounds)) {
      this.markerControllers.get(id)?.pan(this.markerPanDirection, animated);
    }
  }
  private visiblePanMarkerIds(bounds: mapCommon.LatLngBounds): Array<string> {
    const visible: Array<string> = [];
    const south = this.panCell(bounds.southwest.latitude), north = this.panCell(bounds.northeast.latitude);
    const west = this.panCell(bounds.southwest.longitude), east = this.panCell(bounds.northeast.longitude);
    const longitudeCells = west <= east ? east - west + 1
      : this.panCell(180) - west + east - this.panCell(-180) + 2;
    // 视野过大时直接遍历已有网格，避免访问大量空网格。
    if ((north - south + 1) * longitudeCells > this.panCells.size) {
      this.panCells.forEach((bucket: Map<string, MarkerController>) => this.addVisiblePanIds(bucket, bounds, visible));
      return visible;
    }
    for (let lat = south; lat <= north; lat++) {
      if (west <= east) {
        for (let lon = west; lon <= east; lon++) this.addVisiblePanIds(this.panCells.get(`${lat}:${lon}`), bounds, visible);
      } else {
        for (let lon = west; lon <= this.panCell(180); lon++)
          this.addVisiblePanIds(this.panCells.get(`${lat}:${lon}`), bounds, visible);
        for (let lon = this.panCell(-180); lon <= east; lon++)
          this.addVisiblePanIds(this.panCells.get(`${lat}:${lon}`), bounds, visible);
      }
    }
    return visible;
  }
  private panCell(value: number): number { return Math.floor(value / this.panCellSize); }
  private panCellKey(position: mapCommon.LatLng): string {
    return `${this.panCell(position.latitude)}:${this.panCell(position.longitude)}`;
  }
  private removePanMarker(id: string): void {
    const key = this.panCellById.get(id);
    if (key === undefined) return;
    this.panCellById.delete(id);
    const bucket = this.panCells.get(key);
    bucket?.delete(id);
    if (bucket?.size === 0) this.panCells.delete(key);
  }
  private reindexPanMarker(id: string, controller: MarkerController, position?: mapCommon.LatLng): void {
    if (!controller.supportsPan()) { this.removePanMarker(id); return; }
    const previous = this.panCellById.get(id);
    if (previous !== undefined && !position) return;
    const key = this.panCellKey(position ?? controller.getPosition());
    if (key === previous) return;
    this.removePanMarker(id);
    let bucket = this.panCells.get(key);
    if (!bucket) { bucket = new Map(); this.panCells.set(key, bucket); }
    bucket.set(id, controller);
    this.panCellById.set(id, key);
  }
  private addVisiblePanIds(bucket: Map<string, MarkerController> | undefined,
                           bounds: mapCommon.LatLngBounds, result: Array<string>): void {
    bucket?.forEach((controller: MarkerController, id: string) => {
      if (controller.needsPanUpdate() && map.LatLngBoundsUtils.contains(bounds, controller.getPosition()))
        result.push(id);
    });
  }

  /** 地图移动时清空待播放队列；视野内已展开的横幅继续计时。 */
  cancelAutoBannerRotation(): void {
    if (this.autoBannerStartTimer >= 0) clearTimeout(this.autoBannerStartTimer);
    this.autoBannerStartTimer = -1;
    this.autoBannerQueue = [];
    this.autoBannerCursor = 0;
    this.pruneAutoBannerBatch();
  }
  /** 移动时只检查当前展开的最多 3 个标记，离开视野或业务隐藏才收起。 */
  pruneAutoBannerBatch(): void {
    if (this.autoBannerBatch.length === 0) {
      if (this.autoBannerBatchTimer >= 0) clearTimeout(this.autoBannerBatchTimer);
      this.autoBannerBatchTimer = -1;
      return;
    }
    const bounds = this.mapController?.getProjection().getVisibleRegion().bounds;
    if (!bounds) return;
    this.autoBannerBatch = this.autoBannerBatch.filter((id: string) => {
      const controller = this.markerControllers.get(id);
      const visible = controller?.eligibleForAutoBanner() === true &&
        map.LatLngBoundsUtils.contains(bounds, controller.getPosition());
      if (!visible) controller?.setAutoBannerExpanded(false);
      return visible;
    });
    if (this.autoBannerBatch.length === 0) {
      if (this.autoBannerBatchTimer >= 0) clearTimeout(this.autoBannerBatchTimer);
      this.autoBannerBatchTimer = -1;
    }
  }
  scheduleAutoBannerRotation(): void {
    this.cancelAutoBannerRotation();
    this.autoBannerStartTimer = setTimeout(() => {
      this.autoBannerStartTimer = -1;
      const bounds = this.mapController?.getProjection().getVisibleRegion().bounds;
      if (!bounds) return;
      this.autoBannerQueue = this.visiblePanMarkerIds(bounds)
        .filter((id: string) => !this.autoBannerBatch.includes(id)).sort();
      if (this.autoBannerBatch.length === 0) this.advanceAutoBannerBatch();
    }, 500);
  }
  private advanceAutoBannerBatch(): void {
    const bounds = this.mapController?.getProjection().getVisibleRegion().bounds;
    if (!bounds) return;
    while (this.autoBannerBatch.length < 3 && this.autoBannerCursor < this.autoBannerQueue.length) {
      const id = this.autoBannerQueue[this.autoBannerCursor++];
      const controller = this.markerControllers.get(id);
      if (!controller?.eligibleForAutoBanner() ||
        !map.LatLngBoundsUtils.contains(bounds, controller.getPosition())) continue;
      controller.setAutoBannerExpanded(true);
      this.autoBannerBatch.push(id);
    }
    if (this.autoBannerBatch.length > 0) {
      this.autoBannerBatchTimer = setTimeout(() => {
        this.autoBannerBatchTimer = -1;
        for (const id of this.autoBannerBatch) this.markerControllers.get(id)?.setAutoBannerExpanded(false);
        this.autoBannerBatch = [];
        if (this.autoBannerCursor < this.autoBannerQueue.length) {
          // 等上一批收起动画完成后，再展开下一批。
          this.autoBannerBatchTimer = setTimeout(() => {
            this.autoBannerBatchTimer = -1;
            this.advanceAutoBannerBatch();
          }, 500);
        }
      }, 4000);
    }
  }
  private groundKey(position: mapCommon.LatLng): string { return `${position.latitude}:${position.longitude}`; }

  private polylineControllers: Map<string, PolylineController> = new Map();
  private polygonControllers: Map<string, PolygonController> = new Map();
  private circleControllers: Map<string, CircleController> = new Map();
  private groundOverlayControllers: Map<string, GroundOverlayController> = new Map();
  private tileOverlayControllers: Map<string, TileOverlayController> = new Map();
  private heatMapControllers: Map<string, HeatMapController> = new Map();

  /** native marker/polyline/etc id  ->  dart id */
  private nativeToDartId: Map<string, string> = new Map();
  /** dart marker id  ->  whether the marker is clusterable */
  private clusterableMarkers: Map<string, mapCommon.LatLng> = new Map();
  private clusteringEnabled: boolean = false;
  private clusterOverlay: map.ClusterOverlay | null = null;
  private clusterRebuildPending: boolean = false;
  private massPointOverlays: Array<map.MassPointOverlay> = [];
  private massPointIcons: Map<string, image.PixelMap> = new Map();
  private massPointOverlaySequence: number = 0;
  private massPointItemSequence: number = 0;
  private massPointAddQueue: Promise<void> = Promise.resolve();

  private mapController: map.MapComponentController | null = null;
  private context: common.UIAbilityContext | null = null;
  private assetResolver: AssetPathResolver | null = null;

  constructor() {}

  setMethodChannel(channel: MethodChannel): void { this.methodChannel = channel; }
  setMapController(ctrl: map.MapComponentController): void { this.mapController = ctrl; this.emojiAnimator.setMap(ctrl); }
  setContext(ctx: common.UIAbilityContext): void { this.context = ctx; }
  setAssetResolver(resolver: AssetPathResolver): void { this.assetResolver = resolver; }

  setClusteringEnabled(enabled: boolean): void {
    this.clusteringEnabled = enabled;
    this.scheduleClusterRebuild();
  }

  onMethodCall(call: MethodCall, result: MethodResult): void {
    if (!this.mapController) {
      result.error('ERROR', 'MapUtils not initialized', null);
      return;
    }

    switch (call.method) {
      case Method.MARKERS_UPDATE:
        this.handleMarkerUpdate(call, result);
        break;
      case Method.POLYLINES_UPDATE:
        this.handlePolylineUpdate(call, result);
        break;
      case Method.POLYGONS_UPDATE:
        this.handlePolygonUpdate(call, result);
        break;
      case Method.CIRCLES_UPDATE:
        this.handleCircleUpdate(call, result);
        break;
      case Method.MASS_POINTS_ADD:
        this.handleMassPointsAdd(call, result);
        break;
      case Method.GROUND_OVERLAYS_UPDATE:
        this.handleGroundOverlayUpdate(call, result);
        break;
      case Method.TILE_OVERLAYS_UPDATE:
        this.handleTileOverlayUpdate(call, result);
        break;
      case Method.HEAT_MAPS_UPDATE:
        this.handleHeatMapUpdate(call, result);
        break;
      case Method.MARKERS_SHOW_INFO_WINDOW:
      case Method.MARKERS_HIDE_INFO_WINDOW:
      case Method.MARKERS_IS_INFO_WINDOW_SHOWN:
        this.handleMarkerInfoWindow(call, result);
        break;
      case Method.MARKER_IS_CLUSTERABLE:
        this.handleMarkerIsClusterable(call, result);
        break;
      case Method.MARKER_START_ANIMATION:
        this.handleMarkerAnimation(call, result);
        break;
      case Method.CIRCLE_START_ANIMATION:
        // HarmonyOS MapCircle has no animation API. Silently accept the call.
        result.success(null);
        break;
      case Method.CLEAR_TILE_CACHE:
        // No public API. Acknowledge the call so Dart's Future resolves.
        this.handleClearTileCache(call, result);
        break;
      default:
        result.notImplemented();
    }
  }

  // ====================== Append-only mass points ======================

  private handleMassPointsAdd(call: MethodCall, result: MethodResult): void {
    const args = Convert.normalizeCodecValue(call.args) as Record<string, Object>;
    const rawPoints = args?.[Param.MASS_POINTS];
    const verticalOffsetValue = Number(args?.[Param.VERTICAL_OFFSET] ?? 0);
    const verticalOffset = Number.isFinite(verticalOffsetValue) ? Math.max(0, verticalOffsetValue) : 0;
    if (!Array.isArray(rawPoints) || rawPoints.length === 0) {
      result.success(null);
      return;
    }

    (rawPoints as Array<Object>).forEach((value: Object) => {
      const point = value as Record<string, Object>;
      this.markerGroundOffsets.set(this.groundKey(Convert.toLatLng(point[Param.CENTER])), verticalOffset);
    });
    this.markerControllers.forEach((controller: MarkerController) => {
      controller.setGroundOffset(this.markerGroundOffsets.get(this.groundKey(controller.getPosition())) ?? 0);
    });
    const groupsByStyle: Map<string, MassPointGroup> = new Map();
    (rawPoints as Array<Object>).forEach((rawPoint: Object) => {
      const point = rawPoint as Record<string, Object>;
      const screenRadius = Number(point[Param.SCREEN_RADIUS]);
      const color = Number(point[Param.COLOR]);
      if (!Number.isFinite(screenRadius) || screenRadius <= 0 || !Number.isFinite(color)) {
        return;
      }

      const styleKey = `${screenRadius}:${color}`;
      let group = groupsByStyle.get(styleKey);
      if (!group) {
        group = {
          screenRadius: screenRadius,
          color: color,
          items: []
        };
        groupsByStyle.set(styleKey, group);
      }
      group.items.push({
        itemId: `flutter_mass_point_${this.massPointItemSequence++}`,
        position: Convert.toLatLng(point[Param.CENTER])
      });
    });

    const groups: Array<MassPointGroup> = [];
    groupsByStyle.forEach((group: MassPointGroup) => groups.push(group));
    this.massPointAddQueue = this.massPointAddQueue
      .catch(() => {})
      .then(() => this.addMassPointGroups(groups, verticalOffset));
    this.massPointAddQueue
      .then(() => result.success(null))
      .catch((error: Error) => {
        hilog.error(0x0000, TAG, `addMassPoints failed: ${error.message}`);
        // Keep an unsupported native overlay from breaking the Flutter page.
        result.success(null);
      });
  }

  private async addMassPointGroups(groups: Array<MassPointGroup>, verticalOffset: number): Promise<void> {
    const controller = this.mapController;
    if (!controller) {
      throw new Error('MapUtils not initialized');
    }

    if (SDK_API_VERSION < 20) {
      hilog.warn(
        0x0000,
        TAG,
        `MassPointOverlay requires API 20 or later; ignored on API ${SDK_API_VERSION}`
      );
      return;
    }

    for (const group of groups) {
      if (group.items.length === 0) {
        continue;
      }
      const icon = await this.getMassPointIcon(group.screenRadius, group.color, verticalOffset);
      const diameter = Math.max(1, Math.ceil(vp2px(group.screenRadius) * 2));
      const offsetPixels = Math.max(0, Math.round(vp2px(verticalOffset)));
      const overlay = await controller.addMassPointOverlay({
        id: `flutter_mass_overlay_${this.massPointOverlaySequence++}`,
        items: group.items,
        icon: icon,
        anchorU: 0.5,
        anchorV: diameter * 0.5 / (diameter + offsetPixels)
      });
      this.massPointOverlays.push(overlay);
    }
  }

  private async getMassPointIcon(
    screenRadius: number,
    color: number,
    verticalOffset: number
  ): Promise<image.PixelMap> {
    const styleKey = `${screenRadius}:${color}:${verticalOffset}`;
    const cached = this.massPointIcons.get(styleKey);
    if (cached) {
      return cached;
    }

    const pixelRadius = vp2px(screenRadius);
    const diameter = Math.max(1, Math.ceil(pixelRadius * 2));
    const offsetPixels = Math.max(0, Math.round(vp2px(verticalOffset)));
    const height = diameter + offsetPixels;
    const centerX = (diameter - 1) / 2;
    const centerY = centerX + offsetPixels;
    const pixels = new Uint8Array(diameter * height * 4);
    const alpha = (color >>> 24) & 0xFF;
    const red = (color >>> 16) & 0xFF;
    const green = (color >>> 8) & 0xFF;
    const blue = color & 0xFF;

    for (let y = 0; y < height; y++) {
      for (let x = 0; x < diameter; x++) {
        const distance = Math.sqrt(
          (x - centerX) * (x - centerX) + (y - centerY) * (y - centerY)
        );
        const coverage = Math.max(0, Math.min(1, pixelRadius + 0.5 - distance));
        const offset = (y * diameter + x) * 4;
        pixels[offset] = red;
        pixels[offset + 1] = green;
        pixels[offset + 2] = blue;
        pixels[offset + 3] = Math.round(alpha * coverage);
      }
    }

    const icon = await image.createPixelMap(pixels.buffer as ArrayBuffer, {
      size: { width: diameter, height: height },
      srcPixelFormat: image.PixelMapFormat.RGBA_8888,
      pixelFormat: image.PixelMapFormat.RGBA_8888,
      alphaType: image.AlphaType.UNPREMUL,
      editable: false
    });
    this.massPointIcons.set(styleKey, icon);
    return icon;
  }

  private handleClearTileCache(call: MethodCall, result: MethodResult): void {
    const args = Convert.normalizeCodecValue(call.args) as Record<string, string>;
    const tileOverlayId = args?.[Param.TILE_OVERLAY_ID] ?? '';
    hilog.warn(
      0x0000,
      TAG,
      `clearTileCache ignored: HarmonyOS MapKit has no public clearTileCache API tileOverlayId=${tileOverlayId}`
    );
    result.success(null);
  }

  // ====================== Marker update ======================

  private handleMarkerUpdate(call: MethodCall, result: MethodResult): void {
    const args = Convert.normalizeCodecValue(call.args) as Record<string, Object>;
    if (!args) { result.success(null); return; }
    this.queueMarkerWrite(() => this.applyMarkerUpdates(args))
      .then(() => result.success(null))
      .catch((e: Error) => result.error('MARKER_UPDATE_FAILED', e.message, null));
  }

  private queueMarkerWrite(action: () => Promise<void>): Promise<void> {
    // Preserve channel ordering even when a threshold change replaces a native marker.
    const task = this.markerWrites.then(action);
    this.markerWrites = task.catch(() => {});
    return task;
  }

  private async applyMarkerUpdates(args: Record<string, Object>): Promise<void> {
    const visibility = args['markerVisibility'] as Record<string, boolean> | undefined;
    if (visibility) {
      for (const id of Object.keys(visibility)) {
        const ctrl = this.markerControllers.get(id);
        if (!ctrl) continue;
        const requested = visibility[id];
        ctrl.setAlpha(requested ? 1 : 0);
        if (requested && ctrl.minShowMapZoom !== undefined &&
            (!this.engineZoom(ctrl.minShowMapZoom) || ctrl.needsZoomEffects())) this.syncFirstMarkerZoom();
        this.indexZoom(id, ctrl, requested);
        const visible = this.eligible(ctrl.minShowMapZoom) && requested;
        ctrl.nativeMarker().setVisible(this.engineZoom(ctrl.minShowMapZoom) ? requested : visible);
        const inView = visible && ctrl.canPop() && this.popViewport().range(ctrl.getPosition()) === MarkerRange.Inside;
        this.applyZoomEffects(id, ctrl, visible, false, inView);
      }
    }

    const inserts = args[Param.MARKERS_TO_INSERT] as Array<Record<string, Object>>;
    if (inserts) await this.addMarkerBatch(inserts);
    const updates = args[Param.MARKERS_TO_UPDATE] as Array<Record<string, Object>>;
    if (updates) {
      for (const item of updates) await this.updateMarker(item[Param.MARKER_ID] as string, item);
    }
    const deletes = args[Param.MARKERS_TO_DELETE] as Array<string>;
    if (deletes) {
      for (const id of deletes) this.deleteMarker(id);
    }
  }

  private async updateMarker(dartId: string, item: Record<string, Object>): Promise<void> {
    const ctrl = this.markerControllers.get(dartId);
    if (ctrl) {
      const level = this.readMinZoom(item);
      if (level !== ctrl.minShowMapZoom &&
          (this.engineZoom(level) || this.engineZoom(ctrl.minShowMapZoom))) {
        // MarkerOptions.minZoom is a creation option; keep the Dart ID across replacement.
        await this.addMarker(item);
        return;
      }
      this.unindexZoom(dartId, ctrl);
      ctrl.minShowMapZoom = level;
      const requested = item[Param.VISIBLE] !== false;
      if (level !== undefined && (!this.engineZoom(level) || ctrl.needsZoomEffects() ||
          MarkerAppearance.enabled(item) || typeof (item['emojiAnimation'] as Record<string, Object> | undefined)?.['directory'] === 'string')) {
        this.syncFirstMarkerZoom();
      }
      const visible = this.eligible(level) && requested;
      item[Param.VISIBLE] = visible;
      // 引擎负责 minZoom 时，SDK 只接收业务显隐，装饰仍按实际缩放级别启停。
      if (item[Param.POSITION] !== undefined) {
        this.syncMarkerPosition(dartId, ctrl, Convert.toLatLng(item[Param.POSITION]), true);
      }
      const inView = visible && ctrl.canPopOnUpdate(item) &&
        this.popViewport().range(ctrl.getPosition()) === MarkerRange.Inside;
      ctrl.update(item, this.engineZoom(level) ? requested : visible, inView);
      this.emojiAnimator.configure(dartId, ctrl, item);
      this.registerZoom(dartId, ctrl, requested, visible, inView);
      if (item[Param.CLUSTERABLE] !== undefined) {
        const clusterable = item[Param.CLUSTERABLE] as boolean;
        if (clusterable) {
          this.clusterableMarkers.set(dartId, ctrl.getPosition());
        } else {
          this.clusterableMarkers.delete(dartId);
        }
        this.scheduleClusterRebuild();
      } else if (item[Param.POSITION] !== undefined && this.clusterableMarkers.has(dartId)) {
        this.clusterableMarkers.set(dartId, ctrl.getPosition());
        this.scheduleClusterRebuild();
      }
    } else {
      hilog.warn(0x0000, TAG, `marker update ignored: controller not found for dartId=${dartId}`);
    }
  }

  private syncMarkerPosition(id: string, ctrl: MarkerController, position: mapCommon.LatLng, writeMarker: boolean): void {
    if (!ctrl.updatePosition(position, writeMarker)) return;
    ctrl.setGroundOffset(this.markerGroundOffsets.get(this.groundKey(position)) ?? 0);
    this.reindexPanMarker(id, ctrl, position);
  }

  onMarkerDrag(id: string, position: mapCommon.LatLng, finished: boolean): void {
    const ctrl = this.markerControllers.get(id);
    if (!ctrl) return;
    this.syncMarkerPosition(id, ctrl, position, false);
    if (finished && this.clusterableMarkers.has(id)) {
      this.clusterableMarkers.set(id, position);
      this.scheduleClusterRebuild();
    }
  }

  private deleteMarker(dartId: string): void {
    const ctrl = this.markerControllers.get(dartId);
    if (ctrl) {
      const nativeId = ctrl.getNativeId();
      // 移除标记前停止动画，并解除对共享帧资源的引用。
      this.emojiAnimator.remove(dartId);
      this.unindexZoom(dartId, ctrl);
      ctrl.delete();
      this.markerControllers.delete(dartId);
      this.removePanMarker(dartId);
      if (nativeId) this.nativeToDartId.delete(nativeId);
      if (this.clusterableMarkers.delete(dartId)) {
        this.scheduleClusterRebuild();
      }
      hilog.info(0x0000, TAG, `marker deleted dartId=${dartId} nativeId=${nativeId}`);
    } else {
      hilog.warn(0x0000, TAG, `marker delete ignored: controller not found for dartId=${dartId}`);
    }
  }

  private readMinZoom(data: Record<string, Object>): number | undefined {
    const level = data['minShowMapZoom'];
    return typeof level === 'number' && Number.isFinite(level) ? level : undefined;
  }

  private engineZoom(level: number | undefined): boolean {
    return SDK_API_VERSION >= 23 && level !== undefined && level <= 20;
  }

  private syncFirstMarkerZoom(): void {
    if (!this.markerZoom.isEmpty()) return;
    const zoom = this.getCameraPosition()?.zoom;
    if (zoom !== undefined) this.onMarkerZoom(zoom);
  }

  private eligible(level: number | undefined): boolean {
    return level === undefined || this.markerZoom.zoom >= level;
  }

  hasMarkerZoomWork(): boolean { return !this.markerZoom.isEmpty(); }

  onMarkerZoom(zoom: number): void {
    this.markerViewport = undefined;
    let batch: MarkerPopBatch | undefined;
    this.markerZoom.move(zoom, (id: string, eligible: boolean) => {
      const ctrl = this.markerControllers.get(id);
      if (!ctrl) return;
      const checkViewport = eligible && ctrl.hasAppearance();
      if (checkViewport && !batch) batch = new MarkerPopBatch(this.popViewport());
      this.applyZoomEffects(id, ctrl, eligible, !this.engineZoom(ctrl.minShowMapZoom), false,
        checkViewport ? batch : undefined);
    });
    if (!batch) return;
    for (const ctrl of batch.candidates) {
      ctrl.applyVisibility(true, true, this.markerPanDirection, !this.engineZoom(ctrl.minShowMapZoom),
        true, !batch.overflow);
    }
  }

  private popViewport(): MarkerViewport {
    // 批量创建或更新时短暂复用视野，相机移动时由 onMarkerZoom 主动失效。
    const now = Date.now();
    if (this.markerViewport && now - this.viewportTime < 16) return this.markerViewport;
    let bounds: mapCommon.LatLngBounds | undefined;
    try {
      bounds = this.mapController?.getProjection().getVisibleRegion().bounds;
    } catch (_) { /* 地图尚未就绪时直接显示 */ }
    this.viewportTime = now;
    this.markerViewport = new MarkerViewport(bounds);
    return this.markerViewport;
  }

  private applyZoomEffects(id: string, ctrl: MarkerController, visible: boolean, writeMarker: boolean,
    allowPop: boolean, batch?: MarkerPopBatch): void {
    const position = ctrl.getPosition();
    if (ctrl.hasCustomAnimation()) this.syncMarkerPosition(id, ctrl, position, false);
    const opaque = visible && ctrl.hasAlpha();
    let syncDirection = true;
    if (batch) {
      const range = batch.viewport.range(position);
      syncDirection = range !== MarkerRange.Outside;
      if (!batch.overflow && range === MarkerRange.Inside && opaque && ctrl.canPop()) {
        if (batch.candidates.length < this.markerPops.limit) {
          batch.candidates.push(ctrl);
          return;
        }
        batch.overflow = true;
      }
    }
    ctrl.applyVisibility(visible, opaque, this.markerPanDirection, writeMarker, syncDirection, allowPop);
    this.emojiAnimator.setVisible(id, opaque);
  }

  private unindexZoom(id: string, ctrl: MarkerController): void {
    if (ctrl.minShowMapZoom !== undefined) this.markerZoom.remove(id, ctrl.minShowMapZoom);
  }

  private indexZoom(id: string, ctrl: MarkerController, requested: boolean): void {
    const level = ctrl.minShowMapZoom;
    if (level === undefined || (this.engineZoom(level) && !ctrl.needsZoomEffects())) return;
    if (requested) this.markerZoom.insert(id, level);
    else this.markerZoom.remove(id, level);
  }

  private registerZoom(id: string, ctrl: MarkerController, requested: boolean, visible: boolean, inView: boolean): void {
    const level = ctrl.minShowMapZoom;
    if (level !== undefined && (!this.engineZoom(level) || ctrl.needsZoomEffects())) {
      this.indexZoom(id, ctrl, requested);
      this.applyZoomEffects(id, ctrl, visible, !this.engineZoom(level), inView);
    }
    this.reindexPanMarker(id, ctrl);
  }

  // ====================== Polyline update ======================

  private handlePolylineUpdate(call: MethodCall, result: MethodResult): void {
    const args = Convert.normalizeCodecValue(call.args) as Record<string, Object>;
    if (!args) { result.success(null); return; }

    const toInsert = args[Param.POLYLINES_TO_INSERT] as Array<Record<string, Object>>;
    const toUpdate = args[Param.POLYLINES_TO_UPDATE] as Array<Record<string, Object>>;
    const toDelete = args[Param.POLYLINES_TO_DELETE] as Array<string>;

    const tasks: Array<Promise<void>> = [];
    if (Array.isArray(toInsert)) {
      for (const item of toInsert) tasks.push(this.addPolyline(item));
    }
    if (Array.isArray(toUpdate)) {
      for (const item of toUpdate) {
        const ctrl = this.polylineControllers.get(item[Param.POLYLINE_ID] as string ?? '');
        if (ctrl) ctrl.update(item);
      }
    }
    if (Array.isArray(toDelete)) {
      for (const id of toDelete) {
        const c = this.polylineControllers.get(id);
        if (c) {
          const nativeId = c.getNativeId();
          c.delete();
          this.polylineControllers.delete(id);
          if (nativeId) this.nativeToDartId.delete(nativeId);
        }
      }
    }
    Promise.all(tasks).then(() => result.success(null)).catch((e: Error) => {
      hilog.warn(0x0000, TAG, `${call.method} batch failed: ${e.message}`);
      result.success(null);
    });
  }

  // ====================== Polygon update ======================

  private handlePolygonUpdate(call: MethodCall, result: MethodResult): void {
    const args = Convert.normalizeCodecValue(call.args) as Record<string, Object>;
    if (!args) { result.success(null); return; }

    const toInsert = args[Param.POLYGONS_TO_INSERT] as Array<Record<string, Object>>;
    const toUpdate = args[Param.POLYGONS_TO_UPDATE] as Array<Record<string, Object>>;
    const toDelete = args[Param.POLYGONS_TO_DELETE] as Array<string>;

    const tasks: Array<Promise<void>> = [];
    if (Array.isArray(toInsert)) {
      for (const item of toInsert) tasks.push(this.addPolygon(item));
    }
    if (Array.isArray(toUpdate)) {
      for (const item of toUpdate) {
        const ctrl = this.polygonControllers.get(item[Param.POLYGON_ID] as string ?? '');
        if (ctrl) ctrl.update(item);
      }
    }
    if (Array.isArray(toDelete)) {
      for (const id of toDelete) {
        const c = this.polygonControllers.get(id);
        if (c) {
          const nativeId = c.getNativeId();
          c.delete();
          this.polygonControllers.delete(id);
          if (nativeId) this.nativeToDartId.delete(nativeId);
        }
      }
    }
    Promise.all(tasks).then(() => result.success(null)).catch((e: Error) => {
      hilog.warn(0x0000, TAG, `${call.method} batch failed: ${e.message}`);
      result.success(null);
    });
  }

  // ====================== Circle update ======================

  private handleCircleUpdate(call: MethodCall, result: MethodResult): void {
    const args = Convert.normalizeCodecValue(call.args) as Record<string, Object>;
    if (!args) { result.success(null); return; }

    const toInsert = args[Param.CIRCLES_TO_INSERT] as Array<Record<string, Object>>;
    const toUpdate = args[Param.CIRCLES_TO_UPDATE] as Array<Record<string, Object>>;
    const toDelete = args[Param.CIRCLES_TO_DELETE] as Array<string>;

    const tasks: Array<Promise<void>> = [];
    if (Array.isArray(toInsert)) {
      for (const item of toInsert) tasks.push(this.addCircle(item));
    }
    if (Array.isArray(toUpdate)) {
      for (const item of toUpdate) {
        const ctrl = this.circleControllers.get(item[Param.CIRCLE_ID] as string ?? '');
        if (ctrl) ctrl.update(item);
      }
    }
    if (Array.isArray(toDelete)) {
      for (const id of toDelete) {
        const c = this.circleControllers.get(id);
        if (c) {
          const nativeId = c.getNativeId();
          c.delete();
          this.circleControllers.delete(id);
          if (nativeId) this.nativeToDartId.delete(nativeId);
        }
      }
    }
    Promise.all(tasks).then(() => result.success(null)).catch((e: Error) => {
      hilog.warn(0x0000, TAG, `${call.method} batch failed: ${e.message}`);
      result.success(null);
    });
  }

  // ====================== GroundOverlay update ======================

  private handleGroundOverlayUpdate(call: MethodCall, result: MethodResult): void {
    const args = Convert.normalizeCodecValue(call.args) as Record<string, Object>;
    if (!args) { result.success(null); return; }

    const toInsert = args[Param.GROUND_OVERLAYS_TO_INSERT] as Array<Record<string, Object>>;
    const toUpdate = args[Param.GROUND_OVERLAYS_TO_UPDATE] as Array<Record<string, Object>>;
    const toDelete = args[Param.GROUND_OVERLAYS_TO_DELETE] as Array<string>;

    const tasks: Array<Promise<void>> = [];
    if (Array.isArray(toInsert)) {
      for (const item of toInsert) tasks.push(this.addGroundOverlay(item));
    }
    if (Array.isArray(toUpdate)) {
      for (const item of toUpdate) {
        const ctrl = this.groundOverlayControllers.get(item[Param.GROUND_OVERLAY_ID] as string ?? '');
        if (ctrl) ctrl.update(item);
      }
    }
    if (Array.isArray(toDelete)) {
      for (const id of toDelete) {
        const c = this.groundOverlayControllers.get(id);
        if (c) {
          const nativeId = c.getNativeId();
          c.delete();
          this.groundOverlayControllers.delete(id);
          if (nativeId) this.nativeToDartId.delete(nativeId);
        }
      }
    }
    Promise.all(tasks).then(() => result.success(null)).catch((e: Error) => {
      hilog.warn(0x0000, TAG, `${call.method} batch failed: ${e.message}`);
      result.success(null);
    });
  }

  // ====================== TileOverlay update ======================

  private handleTileOverlayUpdate(call: MethodCall, result: MethodResult): void {
    const args = Convert.normalizeCodecValue(call.args) as Record<string, Object>;
    if (!args) { result.success(null); return; }

    const toInsert = args[Param.TILE_OVERLAYS_TO_INSERT] as Array<Record<string, Object>>;
    const toUpdate = args[Param.TILE_OVERLAYS_TO_UPDATE] as Array<Record<string, Object>>;
    const toDelete = args[Param.TILE_OVERLAYS_TO_DELETE] as Array<string>;
    hilog.info(
      0x0000,
      TAG,
      `handleTileOverlayUpdate insert=${Array.isArray(toInsert) ? toInsert.length : 0} ` +
      `update=${Array.isArray(toUpdate) ? toUpdate.length : 0} ` +
      `delete=${Array.isArray(toDelete) ? toDelete.length : 0}`
    );

    if (Array.isArray(toInsert)) {
      for (const item of toInsert) {
        hilog.info(0x0000, TAG, `tileOverlay insert payload ${describeTileOverlay(item)}`);
        this.addTileOverlay(item);
      }
    }
    if (Array.isArray(toUpdate)) {
      for (const item of toUpdate) {
        const id = item[Param.TILE_OVERLAY_ID] as string ?? '';
        hilog.info(0x0000, TAG, `tileOverlay update payload ${describeTileOverlay(item)}`);
        const ctrl = this.tileOverlayControllers.get(id);
        if (ctrl) {
          ctrl.update(item);
        } else {
          hilog.warn(0x0000, TAG, `tileOverlay update ignored: controller not found id=${id}`);
        }
      }
    }
    if (Array.isArray(toDelete)) {
      for (const id of toDelete) {
        const c = this.tileOverlayControllers.get(id);
        if (c) {
          const nativeId = c.getNativeId();
          c.delete();
          this.tileOverlayControllers.delete(id);
          if (nativeId) this.nativeToDartId.delete(nativeId);
          hilog.info(0x0000, TAG, `tileOverlay deleted id=${id} nativeId=${nativeId}`);
        } else {
          hilog.warn(0x0000, TAG, `tileOverlay delete ignored: controller not found id=${id}`);
        }
      }
    }
    result.success(null);
  }

  // ====================== HeatMap update ======================

  private handleHeatMapUpdate(call: MethodCall, result: MethodResult): void {
    const args = Convert.normalizeCodecValue(call.args) as Record<string, Object>;
    if (!args) { result.success(null); return; }

    const toInsert = args[Param.HEAT_MAPS_TO_INSERT] as Array<Record<string, Object>>;
    const toUpdate = args[Param.HEAT_MAPS_TO_UPDATE] as Array<Record<string, Object>>;
    const toDelete = args[Param.HEAT_MAPS_TO_DELETE] as Array<string>;

    const tasks: Array<Promise<void>> = [];
    if (Array.isArray(toInsert)) {
      for (const item of toInsert) tasks.push(this.addHeatMap(item));
    }
    if (Array.isArray(toUpdate)) {
      for (const item of toUpdate) {
        const ctrl = this.heatMapControllers.get(item[Param.HEAT_MAP_ID] as string ?? '');
        if (ctrl) ctrl.update(item);
      }
    }
    if (Array.isArray(toDelete)) {
      for (const id of toDelete) {
        const c = this.heatMapControllers.get(id);
        if (c) {
          c.delete();
          this.heatMapControllers.delete(id);
        }
      }
    }
    Promise.all(tasks).then(() => result.success(null)).catch((e: Error) => {
      hilog.warn(0x0000, TAG, `${call.method} batch failed: ${e.message}`);
      result.success(null);
    });
  }

  // ====================== Add helpers ======================

  private async addMarker(data: Record<string, Object>): Promise<void> {
    const controller = this.mapController;
    if (!controller) return;
    let prepared: MarkerAppearance | undefined;
    try {
      const dartId = (data[Param.MARKER_ID] as string) ?? '';
      const opts = Convert.toMarkerOptions(data);
      const level = this.readMinZoom(data);
      const requestedVisible = opts.visible !== false;
      if (SDK_API_VERSION >= 23 && level !== undefined) {
        opts.minZoom = Math.max(2, Math.min(20, level));
      }
      const iconData = data[Param.ICON];
      if (iconData !== undefined && iconData !== null) {
        if (MarkerAppearance.enabled(data) &&
            typeof (data['emojiAnimation'] as Record<string, Object> | undefined)?.['directory'] !== 'string') {
          prepared = new MarkerAppearance(this.markerImages, this.markerPops);
          await prepared.prepare(data, opts,
            this.markerGroundOffsets.get(this.groundKey(opts.position)) ?? 0, this.markerPanDirection);
        } else if (Convert.isFromBytesIcon(iconData)) {
          const pixelMap = await Convert.fromBytesToPixelMap(iconData);
          if (pixelMap) {
            opts.icon = pixelMap;
          } else {
            hilog.warn(0x0000, TAG, `addMarker bytes icon unresolved dartId=${dartId}`);
          }
        } else if (Convert.isFromAssetIcon(iconData) && this.context && this.assetResolver) {
          const ref = Convert.parseAssetIcon(iconData);
          if (ref) {
            const path = this.assetResolver(ref.assetName, ref.packageName);
            const pixelMap = await Convert.fromAssetToPixelMap(this.context, path);
            if (pixelMap) {
              opts.icon = pixelMap;
            } else {
              hilog.warn(0x0000, TAG, `addMarker asset icon unresolved dartId=${dartId} path=${path}`);
            }
          }
        }
      }
      if (controller !== this.mapController) return;
      if (level !== undefined && !this.engineZoom(level)) this.syncFirstMarkerZoom();
      if (!this.engineZoom(level)) opts.visible = requestedVisible && this.eligible(level);
      const marker = await controller.addMarker(opts);
      if (controller !== this.mapController) { marker.remove(); return; }
      const id = dartId.length > 0 ? dartId : (marker.getId() ?? `m_${Date.now()}`);
      const markerController = new MarkerController(marker, opts, this.context, this.assetResolver, this.markerImages,
        this.markerPops);
      const previous = this.markerControllers.get(id);
      if (previous) {
        this.unindexZoom(id, previous);
        this.removePanMarker(id);
        this.nativeToDartId.delete(previous.getNativeId());
        this.emojiAnimator.remove(id);
        previous.delete();
      }
      markerController.minShowMapZoom = level;
      if (level !== undefined && (!this.engineZoom(level) || MarkerAppearance.enabled(data) ||
          typeof (data['emojiAnimation'] as Record<string, Object> | undefined)?.['directory'] === 'string')) {
        this.syncFirstMarkerZoom();
      }
      const visible = requestedVisible && this.eligible(level);
      data[Param.VISIBLE] = visible;
      this.markerControllers.set(id, markerController);
      this.emojiAnimator.configure(id, markerController, data);
      const inView = visible && markerController.hasAlpha() && prepared?.canPop() === true &&
        this.popViewport().range(opts.position) === MarkerRange.Inside;
      markerController.configureAppearance(data,
        this.markerGroundOffsets.get(this.groundKey(opts.position)) ?? 0, this.markerPanDirection, inView, prepared);
      prepared = undefined;
      this.registerZoom(id, markerController, requestedVisible, visible, inView);
      const nativeId = marker.getId() ?? '';
      if (nativeId) this.nativeToDartId.set(nativeId, id);

      // Apply animation immediately after creation (Dart sends Param.ANIMATION inline).
      const animRaw = data[Param.ANIMATION];
      if (animRaw !== undefined && animRaw !== null && animRaw !== '[]') {
        // Reuse update() path so the JSON-string decode happens in one place.
        const animOnly: Record<string, Object> = {};
        animOnly[Param.ANIMATION] = animRaw;
        this.markerControllers.get(id)!.update(animOnly);
      }

      if (data[Param.CLUSTERABLE] === true) {
        this.clusterableMarkers.set(id, opts.position);
        this.scheduleClusterRebuild();
      } else if (previous && this.clusterableMarkers.delete(id)) {
        this.scheduleClusterRebuild();
      }
    } catch (e) {
      hilog.error(0x0000, TAG, `addMarker error: ${e}`);
      throw e as Error;
    } finally {
      // 地图销毁或 addMarker 失败时，预合成的位图尚未交给 MarkerController。
      prepared?.dispose();
    }
  }

  private async addPolyline(data: Record<string, Object>): Promise<void> {
    try {
      const dartId = (data[Param.POLYLINE_ID] as string) ?? '';
      const opts = Convert.toPolylineOptions(data);
      const pl = await this.mapController!.addPolyline(opts);
      const id = dartId.length > 0 ? dartId : (pl.getId() ?? `pl_${Date.now()}`);
      this.polylineControllers.set(id, new PolylineController(pl));
      const nativeId = pl.getId() ?? '';
      if (nativeId) this.nativeToDartId.set(nativeId, id);
    } catch (e) {
      hilog.error(0x0000, TAG, `addPolyline error: ${e}`);
    }
  }

  private async addPolygon(data: Record<string, Object>): Promise<void> {
    try {
      const dartId = (data[Param.POLYGON_ID] as string) ?? '';
      const opts = Convert.toPolygonOptions(data);
      const pg = await this.mapController!.addPolygon(opts);
      const id = dartId.length > 0 ? dartId : (pg.getId() ?? `pg_${Date.now()}`);
      this.polygonControllers.set(id, new PolygonController(pg));
      const nativeId = pg.getId() ?? '';
      if (nativeId) this.nativeToDartId.set(nativeId, id);
    } catch (e) {
      hilog.error(0x0000, TAG, `addPolygon error: ${e}`);
    }
  }

  private async addCircle(data: Record<string, Object>): Promise<void> {
    try {
      const dartId = (data[Param.CIRCLE_ID] as string) ?? '';
      const opts = Convert.toCircleOptions(data);
      const circle = await this.mapController!.addCircle(opts);
      const id = dartId.length > 0 ? dartId : (circle.getId() ?? `c_${Date.now()}`);
      this.circleControllers.set(id, new CircleController(circle));
      const nativeId = circle.getId() ?? '';
      if (nativeId) this.nativeToDartId.set(nativeId, id);
    } catch (e) {
      hilog.error(0x0000, TAG, `addCircle error: ${e}`);
    }
  }

  private async addGroundOverlay(data: Record<string, Object>): Promise<void> {
    try {
      const dartId = (data[Param.GROUND_OVERLAY_ID] as string) ?? '';
      const opts = Convert.toImageOverlayParams(data);

      // Resolve the image up-front so addImageOverlay has something usable.
      const iconData = data[Param.IMAGE_DESCRIPTOR];
      if (iconData !== undefined && iconData !== null) {
        if (Convert.isFromBytesIcon(iconData)) {
          const pixelMap = await Convert.fromBytesToPixelMap(iconData);
          if (pixelMap) opts.image = pixelMap;
        } else if (Convert.isFromAssetIcon(iconData) && this.context && this.assetResolver) {
          const ref = Convert.parseAssetIcon(iconData);
          if (ref) {
            const path = this.assetResolver(ref.assetName, ref.packageName);
            const pixelMap = await Convert.fromAssetToPixelMap(this.context, path);
            if (pixelMap) opts.image = pixelMap;
          }
        }
      }
      if (opts.image === '' || opts.image === undefined || opts.image === null) {
        hilog.warn(0x0000, TAG, `addGroundOverlay: image could not be resolved, skipping ${dartId}`);
        return;
      }
      const go = await this.mapController!.addImageOverlay(opts);
      const id = dartId.length > 0 ? dartId : `go_${Date.now()}`;
      this.groundOverlayControllers.set(id, new GroundOverlayController(go, this.context, this.assetResolver));
      const nativeId = go.getId() ?? '';
      if (nativeId) this.nativeToDartId.set(nativeId, id);
    } catch (e) {
      hilog.error(0x0000, TAG, `addGroundOverlay error: ${e}`);
    }
  }

  private addTileOverlay(data: Record<string, Object>): void {
    try {
      const dartId = (data[Param.TILE_OVERLAY_ID] as string) ?? '';
      hilog.info(0x0000, TAG, `addTileOverlay start ${describeTileOverlay(data)}`);
      const opts = Convert.toTileOverlayOptions(data);
      if (!opts.tileUrl || String(opts.tileUrl).length === 0) {
        hilog.warn(0x0000, TAG, `addTileOverlay skipped unsupported provider id=${dartId}`);
        return;
      }
      hilog.info(
        0x0000,
        TAG,
        `addTileOverlay calling MapKit id=${dartId} tileUrl=${String(opts.tileUrl ?? '')} ` +
        `visible=${String(opts.visible)} fadeIn=${String(opts.fadeIn)} zIndex=${String(opts.zIndex)}`
      );
      const to = this.mapController!.addTileOverlay(opts);
      const id = dartId.length > 0 ? dartId : `to_${Date.now()}`;
      this.tileOverlayControllers.set(id, new TileOverlayController(to));
      const nativeId = to.getId() ?? '';
      if (nativeId) this.nativeToDartId.set(nativeId, id);
      hilog.info(0x0000, TAG, `addTileOverlay success id=${id} nativeId=${nativeId} total=${this.tileOverlayControllers.size}`);
    } catch (e) {
      hilog.error(0x0000, TAG, `addTileOverlay error: ${e}`);
    }
  }

  private async addHeatMap(data: Record<string, Object>): Promise<void> {
    try {
      const dartId = (data[Param.HEAT_MAP_ID] as string) ?? '';
      const opts = Convert.toHeatMapOptions(data);
      const hm = await this.mapController!.addHeatmap(opts);
      const id = dartId.length > 0 ? dartId : `hm_${Date.now()}`;
      this.heatMapControllers.set(id, new HeatMapController(hm, id));
    } catch (e) {
      hilog.error(0x0000, TAG, `addHeatMap error: ${e}`);
    }
  }

  // ====================== Init from creationParams ======================

  async initMarkers(markers: Array<Record<string, Object>>): Promise<void> {
    await this.queueMarkerWrite(() => this.addMarkerBatch(markers));
  }

  private async addMarkerBatch(markers: Array<Record<string, Object>>): Promise<void> {
    // SDK promises may resolve without yielding the ArkUI thread. Yield during long
    // imports so input, map rendering and the watchdog can run between slices.
    let sliceStart = Date.now();
    for (let i = 0; i < markers.length; i++) {
      await this.addMarker(markers[i]);
      if (markers.length > 1 && (Date.now() - sliceStart >= 8 || (i + 1) % 64 === 0)) {
        await new Promise<void>(resolve => setTimeout(resolve, 16));
        sliceStart = Date.now();
      }
    }
  }
  async initPolylines(polylines: Array<Record<string, Object>>): Promise<void> {
    for (const p of polylines) await this.addPolyline(p);
  }
  async initPolygons(polygons: Array<Record<string, Object>>): Promise<void> {
    for (const p of polygons) await this.addPolygon(p);
  }
  async initCircles(circles: Array<Record<string, Object>>): Promise<void> {
    for (const c of circles) await this.addCircle(c);
  }
  async initGroundOverlays(overlays: Array<Record<string, Object>>): Promise<void> {
    for (const o of overlays) await this.addGroundOverlay(o);
  }
  async initTileOverlays(overlays: Array<Record<string, Object>>): Promise<void> {
    for (const o of overlays) this.addTileOverlay(o);
  }
  async initHeatMaps(heatMaps: Array<Record<string, Object>>): Promise<void> {
    for (const h of heatMaps) await this.addHeatMap(h);
  }

  // ====================== InfoWindow / Animation handlers ======================

  private handleMarkerInfoWindow(call: MethodCall, result: MethodResult): void {
    const args = Convert.normalizeCodecValue(call.args) as Record<string, string>;
    const markerId = args?.[Param.MARKER_ID];
    if (!markerId) { result.error('ERROR', 'markerId required', null); return; }
    const ctrl = this.markerControllers.get(markerId);
    if (!ctrl) { result.error('NOT_FOUND', `Marker ${markerId} not found`, null); return; }
    switch (call.method) {
      case Method.MARKERS_SHOW_INFO_WINDOW: ctrl.showInfoWindow(); result.success(null); break;
      case Method.MARKERS_HIDE_INFO_WINDOW: ctrl.hideInfoWindow(); result.success(null); break;
      case Method.MARKERS_IS_INFO_WINDOW_SHOWN: result.success(ctrl.isInfoWindowShown()); break;
      default: result.notImplemented();
    }
  }

  private handleMarkerIsClusterable(call: MethodCall, result: MethodResult): void {
    const args = Convert.normalizeCodecValue(call.args) as Record<string, string>;
    const markerId = args?.[Param.MARKER_ID] ?? '';
    result.success(this.clusterableMarkers.has(markerId));
  }

  private handleMarkerAnimation(call: MethodCall, result: MethodResult): void {
    const args = Convert.normalizeCodecValue(call.args) as Record<string, string>;
    const mid = args?.[Param.MARKER_ID];
    hilog.info(0x0000, TAG, `handleMarkerAnimation markerId=${String(mid ?? '')}`);
    if (mid && this.markerControllers.has(mid)) {
      this.markerControllers.get(mid)!.startAnimation();
    } else {
      hilog.warn(0x0000, TAG, `handleMarkerAnimation ignored: controller not found markerId=${String(mid ?? '')}`);
    }
    result.success(null);
  }

  // ====================== Clustering ======================

  /**
   * Debounce cluster overlay rebuilds so a batch of marker updates results in
   * a single addClusterOverlay call rather than one per marker.
   */
  private scheduleClusterRebuild(): void {
    if (this.clusterRebuildPending) return;
    this.clusterRebuildPending = true;
    Promise.resolve().then(() => {
      this.clusterRebuildPending = false;
      this.rebuildClusterOverlay();
    });
  }

  private rebuildClusterOverlay(): void {
    if (!this.mapController) return;
    // Remove any previous cluster overlay before re-adding.
    if (this.clusterOverlay) {
      try { this.clusterOverlay.remove(); } catch (e) { /* ignore */ }
      this.clusterOverlay = null;
    }
    if (!this.clusteringEnabled || this.clusterableMarkers.size === 0) return;

    const items: Array<mapCommon.ClusterItem> = [];
    this.clusterableMarkers.forEach((pos: mapCommon.LatLng) => {
      // ClusterItem is abstract; the API accepts any { position: LatLng } shape.
      const item = { position: pos } as mapCommon.ClusterItem;
      items.push(item);
    });

    const params: mapCommon.ClusterOverlayParams = {
      clusterItems: items,
      distance: 50
    };
    this.mapController.addClusterOverlay(params)
      .then((overlay: map.ClusterOverlay) => {
        this.clusterOverlay = overlay;
        hilog.info(0x0000, TAG, `ClusterOverlay rebuilt with ${items.length} items`);
      })
      .catch((e: Error) => {
        hilog.warn(0x0000, TAG, `addClusterOverlay failed: ${e.message}`);
      });
  }

  // ====================== Lookup helpers (used by listener handler) ======================

  findDartIdByMarkerRef(marker: map.Marker): string {
    const nativeId = marker.getId() ?? '';
    return this.nativeToDartId.get(nativeId) ?? nativeId;
  }

  findDartIdByPolylineRef(polyline: map.MapPolyline): string {
    const nativeId = polyline.getId() ?? '';
    return this.nativeToDartId.get(nativeId) ?? nativeId;
  }

  findDartIdByPolygonRef(polygon: map.MapPolygon): string {
    const nativeId = polygon.getId() ?? '';
    return this.nativeToDartId.get(nativeId) ?? nativeId;
  }

  findDartIdByCircleRef(circle: map.MapCircle): string {
    const nativeId = circle.getId() ?? '';
    return this.nativeToDartId.get(nativeId) ?? nativeId;
  }

  findDartIdByImageOverlayRef(overlay: map.ImageOverlay): string {
    const nativeId = overlay.getId() ?? '';
    return this.nativeToDartId.get(nativeId) ?? nativeId;
  }

  getCameraPosition(): mapCommon.CameraPosition | null {
    if (!this.mapController) return null;
    try { return this.mapController.getCameraPosition(); } catch (e) {
      hilog.error(0x0000, TAG, `getCameraPosition failed: ${e}`);
      return null;
    }
  }

  dispose(): void {
    this.emojiAnimator.dispose();
    this.cancelAutoBannerRotation();
    if (this.autoBannerBatchTimer >= 0) clearTimeout(this.autoBannerBatchTimer);
    this.autoBannerBatchTimer = -1;
    this.autoBannerBatch = [];
    this.massPointOverlays.forEach((overlay: map.MassPointOverlay) => {
      try { overlay.remove(); } catch (e) { /* ignore */ }
    });
    this.massPointOverlays = [];
    this.massPointIcons.forEach((icon: image.PixelMap) => {
      icon.release().catch(() => {});
    });
    this.massPointIcons.clear();

    if (this.clusterOverlay) {
      try { this.clusterOverlay.remove(); } catch (e) { /* ignore */ }
      this.clusterOverlay = null;
    }
    this.markerControllers.forEach(c => c.delete());
    this.polylineControllers.forEach(c => c.delete());
    this.polygonControllers.forEach(c => c.delete());
    this.circleControllers.forEach(c => c.delete());
    this.groundOverlayControllers.forEach(c => c.delete());
    this.tileOverlayControllers.forEach(c => c.delete());
    this.heatMapControllers.forEach(c => c.delete());

    this.markerControllers.clear();
    this.markerZoom = new MarkerZoomIndex();
    this.panCells.clear();
    this.panCellById.clear();
    this.markerGroundOffsets.clear();
    this.polylineControllers.clear();
    this.polygonControllers.clear();
    this.circleControllers.clear();
    this.groundOverlayControllers.clear();
    this.tileOverlayControllers.clear();
    this.heatMapControllers.clear();
    this.nativeToDartId.clear();
    this.clusterableMarkers.clear();

    this.mapController = null;
    this.methodChannel = null;
  }
}
