import 'dart:math';
import 'dart:typed_data';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:huawei_map_ohos/huawei_map_ohos.dart';

// Run with an Android app configured for Huawei Map Kit. HUAWEI_MAP_API_KEY
// optionally supplies the client key when the host sets it at runtime.
void main() {
  WidgetsFlutterBinding.ensureInitialized();
  const apiKey = String.fromEnvironment('HUAWEI_MAP_API_KEY');
  if (apiKey.isNotEmpty) HuaweiMapInitializer.setApiKey(apiKey: apiKey);
  HuaweiMapInitializer.initializeMap('CN');
  runApp(const MaterialApp(home: NewMassPointDemo()));
}

Float64List _points(int count) {
  final random = Random(42);
  final values = Float64List(count * 4);
  for (int i = 0; i < count; i++) {
    final spread = i.isEven ? 0.04 : 0.6;
    values[i * 4] = 30.58 + (random.nextDouble() - 0.5) * spread;
    values[i * 4 + 1] = 114.30 + (random.nextDouble() - 0.5) * spread;
    values[i * 4 + 2] = i.isEven ? 3 : 4;
    values[i * 4 + 3] = i.isEven ? 0xff15a678 : 0xffeb6348;
  }
  return values;
}

class NewMassPointDemo extends StatefulWidget {
  const NewMassPointDemo({Key? key}) : super(key: key);

  @override
  State<NewMassPointDemo> createState() => _NewMassPointDemoState();
}

class _NewMassPointDemoState extends State<NewMassPointDemo> {
  NewMassPointOverlay? overlay;
  bool loading = false;
  String status = '';

  Future<void> load(int count) async {
    setState(() => loading = true);
    try {
      final data = await compute(_points, count);
      if (!mounted) return;
      await overlay!.setPackedPoints(data);
      if (mounted) setState(() => status = '$count 个点');
    } catch (error) {
      if (mounted) setState(() => status = error.toString());
    } finally {
      if (mounted) setState(() => loading = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: Column(
        children: [
          Expanded(
            child: HuaweiMap(
              initialCameraPosition: const CameraPosition(
                target: LatLng(30.58, 114.30),
                zoom: 12,
              ),
              onMapCreated: (controller) {
                setState(() => overlay = controller.newMassPointOverlay);
              },
            ),
          ),
          SafeArea(
            top: false,
            child: Column(
              children: [
                Text(status),
                Row(
                  mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                  children: [
                    for (final n in [10000, 100000, 0])
                      TextButton(
                        onPressed:
                            loading || overlay == null ? null : () => load(n),
                        child: Text(n == 0 ? '清除' : '$n'),
                      ),
                  ],
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}
