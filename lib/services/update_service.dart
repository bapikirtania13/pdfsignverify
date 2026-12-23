import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:url_launcher/url_launcher.dart';
import 'verification_service.dart';

enum AppUpdateStatus {
  checking,
  upToDate,
  updateAvailable,
  downloaded,
  unavailable,
}

class AppUpdateState {
  final AppUpdateStatus status;
  final int? availableVersionCode;
  final String currentVersion;
  final String? message;

  const AppUpdateState({
    required this.status,
    this.availableVersionCode,
    this.currentVersion = '',
    this.message,
  });

  bool get hasUpdate =>
      status == AppUpdateStatus.updateAvailable ||
      status == AppUpdateStatus.downloaded;

  AppUpdateState copyWith({
    AppUpdateStatus? status,
    int? availableVersionCode,
    String? currentVersion,
    String? message,
  }) {
    return AppUpdateState(
      status: status ?? this.status,
      availableVersionCode: availableVersionCode ?? this.availableVersionCode,
      currentVersion: currentVersion ?? this.currentVersion,
      message: message,
    );
  }
}

/// Service that checks and triggers Google Play Store updates automatically
/// using the official Play In-App Updates API via native MethodChannel.
/// Zero manual version configuration is required.
class UpdateService {
  static const MethodChannel _channel =
      MethodChannel('com.pdfsignverify/update');

  static const String packageName = 'com.pdfsignverify.pdf_sign_verify';
  static const String playStoreMarketUrl =
      'market://details?id=$packageName';
  static const String playStoreWebUrl =
      'https://play.google.com/store/apps/details?id=$packageName';

  static final ValueNotifier<AppUpdateState> stateNotifier =
      ValueNotifier<AppUpdateState>(
    const AppUpdateState(status: AppUpdateStatus.unavailable),
  );

  static bool _initialized = false;
  static bool _isChecking = false;

  static AppUpdateState get currentState => stateNotifier.value;

  static VoidCallback? onUpdateDownloadedCallback;

  static void initialize({VoidCallback? onUpdateDownloaded}) {
    if (onUpdateDownloaded != null) {
      onUpdateDownloadedCallback = onUpdateDownloaded;
    }
    if (_initialized) return;
    _initialized = true;

    _channel.setMethodCallHandler((call) async {
      if (call.method == 'onUpdateDownloaded') {
        stateNotifier.value = stateNotifier.value.copyWith(
          status: AppUpdateStatus.downloaded,
        );
        onUpdateDownloadedCallback?.call();
      }
    });
  }

  /// Automatically queries Google Play Store for a newer version.
  static Future<AppUpdateState> checkForUpdate({bool silent = true}) async {
    initialize();
    if (_isChecking) return stateNotifier.value;
    _isChecking = true;

    final previousState = stateNotifier.value;
    String currentVersion = previousState.currentVersion;
    if (currentVersion.isEmpty) {
      currentVersion = await VerificationService.getAppVersion();
    }

    if (!silent) {
      stateNotifier.value = previousState.copyWith(
        status: AppUpdateStatus.checking,
        currentVersion: currentVersion,
      );
    }

    try {
      final raw = await _channel.invokeMapMethod<String, dynamic>(
        'checkForUpdate',
      );
      final statusStr = raw?['status'] as String? ?? 'UNAVAILABLE';
      final availableVersionCode = raw?['availableVersionCode'] as int?;
      final message = raw?['message'] as String?;

      AppUpdateStatus status;
      switch (statusStr) {
        case 'UPDATE_DOWNLOADED':
          status = AppUpdateStatus.downloaded;
          break;
        case 'UPDATE_AVAILABLE':
          status = AppUpdateStatus.updateAvailable;
          break;
        case 'UP_TO_DATE':
          status = AppUpdateStatus.upToDate;
          break;
        default:
          status = AppUpdateStatus.unavailable;
          break;
      }

      final nextState = AppUpdateState(
        status: status,
        availableVersionCode: availableVersionCode,
        currentVersion: currentVersion,
        message: message,
      );
      stateNotifier.value = nextState;
      return nextState;
    } catch (e) {
      debugPrint('[UpdateService] checkForUpdate error: $e');
      final fallback = AppUpdateState(
        status: previousState.hasUpdate
            ? previousState.status
            : AppUpdateStatus.unavailable,
        availableVersionCode: previousState.availableVersionCode,
        currentVersion: currentVersion,
        message: e.toString(),
      );
      stateNotifier.value = fallback;
      return fallback;
    } finally {
      _isChecking = false;
    }
  }

  /// Launches Play Store's official in-app update dialog.
  /// Returns true if an in-app flow started or completed, false if fallback needed.
  static Future<String> startUpdate() async {
    initialize();
    try {
      final result = await _channel.invokeMethod<String>('startUpdate');
      return result ?? 'FALLBACK_STORE';
    } catch (e) {
      debugPrint('[UpdateService] startUpdate error: $e');
      return 'FALLBACK_STORE';
    }
  }

  /// Completes a downloaded Flexible update and restarts the app.
  static Future<bool> completeUpdate() async {
    initialize();
    try {
      final ok = await _channel.invokeMethod<bool>('completeUpdate');
      return ok ?? false;
    } catch (e) {
      debugPrint('[UpdateService] completeUpdate error: $e');
      return false;
    }
  }

  /// Opens the app's listing directly on Google Play Store.
  static Future<bool> openPlayStore() async {
    try {
      final openedNative = await _channel.invokeMethod<bool>('openPlayStore');
      if (openedNative == true) return true;
    } catch (_) {
      // Fall back to url_launcher
    }

    try {
      final marketUri = Uri.parse(playStoreMarketUrl);
      if (await launchUrl(marketUri, mode: LaunchMode.externalApplication)) {
        return true;
      }
    } catch (_) {
      // Fall back to web Play Store URL
    }

    try {
      final webUri = Uri.parse(playStoreWebUrl);
      return await launchUrl(webUri, mode: LaunchMode.externalApplication);
    } catch (e) {
      debugPrint('[UpdateService] openPlayStore error: $e');
      return false;
    }
  }
}
