part of '../../huawei_map_ohos.dart';

/// A colored dot in the Android mass-point overlay.
@immutable
class NewMassPoint {
  const NewMassPoint({
    required this.center,
    this.radius = 4,
    this.color = 0xff22c55e,
  });

  final LatLng center;

  /// Screen radius in logical pixels, including during zoom and tilt.
  final double radius;

  /// Unsigned ARGB color.
  final int color;
}

/// A non-interactive Android overlay owned by one [HuaweiMapController].
///
/// The renderer batches dots directly on screen. Dense regions show representative
/// points at low zoom and reveal more points as the user zooms in.
class NewMassPointOverlay {
  NewMassPointOverlay._(int mapId)
      : _channel = MethodChannel('${_mapChannel}_$mapId/NewMassPointOverlay');

  final MethodChannel _channel;

  /// Replaces the entire dataset. An empty list clears the overlay.
  Future<void> setPoints(List<NewMassPoint> points) {
    final values = Float64List(points.length * 4);
    var offset = 0;
    for (final point in points) {
      values[offset++] = point.center.lat;
      values[offset++] = point.center.lng;
      values[offset++] = point.radius;
      values[offset++] = point.color.toDouble();
    }
    return setPackedPoints(values);
  }

  /// Replaces the dataset from [latitude, longitude, radius, ARGB] tuples.
  /// Pass a typed buffer directly when the data already comes in bulk.
  /// Completes once the map view has accepted the new dataset.
  Future<void> setPackedPoints(Float64List values) {
    if (!Platform.isAndroid) {
      throw UnsupportedError('NewMassPointOverlay requires Android.');
    }
    if (values.length % 4 != 0) {
      throw ArgumentError('Each point requires four values.');
    }
    return _channel.invokeMethod<void>('setPoints', values);
  }

  /// Appends [latitude, longitude, radius, ARGB] tuples to this map. The
  /// vertical offset is in logical screen pixels, positive downwards.
  Future<void> addPackedPoints(Float64List values,
      {double verticalOffset = 0}) {
    if (values.length % 4 != 0 ||
        !verticalOffset.isFinite ||
        verticalOffset < 0) {
      throw ArgumentError(
          'Expected four values per point and a non-negative verticalOffset.');
    }
    if (values.isEmpty) return Future<void>.value();
    return _channel.invokeMethod<void>('addPoints', {
      'points': values,
      'verticalOffset': verticalOffset,
    });
  }

  Future<void> clear() => setPackedPoints(Float64List(0));
}
