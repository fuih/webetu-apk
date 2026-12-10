import 'dart:convert';
import 'package:http/http.dart' as http;

import 'background_service.dart';

class AppUpdateInfo {
  final String currentVersion;
  final String latestVersion;
  final String releaseTag;
  final String releaseTitle;
  final String releaseNotes;
  final String releaseUrl;
  final bool hasUpdate;

  const AppUpdateInfo({
    required this.currentVersion,
    required this.latestVersion,
    required this.releaseTag,
    required this.releaseTitle,
    required this.releaseNotes,
    required this.releaseUrl,
    required this.hasUpdate,
  });
}

class UpdateService {
  static const String githubRepo = 'fuih/webetu-apk';
  static const String latestReleaseApiUrl =
      'https://api.github.com/repos/$githubRepo/releases/latest';
  static const String releasesPageUrl =
      'https://github.com/$githubRepo/releases/latest';

  /// Normalizes a version string like `v1.4.0+6` or `1.4.0-beta` to `[1, 4, 0]`.
  static List<int> parseVersionParts(String version) {
    final cleaned = version
        .trim()
        .replaceFirst(RegExp(r'^[vV]'), '')
        .split('+')
        .first
        .split('-')
        .first;
    return cleaned
        .split('.')
        .map((segment) => int.tryParse(segment.trim()) ?? 0)
        .toList();
  }

  /// Returns true strictly when [latest] is semantically newer than [current].
  static bool isVersionNewer(String latest, String current) {
    final latestParts = parseVersionParts(latest);
    final currentParts = parseVersionParts(current);
    final maxLen =
        latestParts.length > currentParts.length ? latestParts.length : currentParts.length;

    for (int i = 0; i < maxLen; i++) {
      final l = i < latestParts.length ? latestParts[i] : 0;
      final c = i < currentParts.length ? currentParts[i] : 0;
      if (l > c) return true;
      if (l < c) return false;
    }
    return false;
  }

  /// Checks GitHub Releases API for a newer version of WebEtu Resto.
  /// Throws a user-friendly exception on network/API failure (for manual checks).
  static Future<AppUpdateInfo> checkForUpdate({
    http.Client? client,
    String? currentVersionOverride,
  }) async {
    final currentVersion =
        currentVersionOverride ?? await BackgroundReservationService.getAppVersion();

    final httpClient = client ?? http.Client();
    try {
      final resp = await httpClient.get(
        Uri.parse(latestReleaseApiUrl),
        headers: const {
          'Accept': 'application/vnd.github+json',
          'User-Agent': 'WebEtu-Resto-Android',
        },
      ).timeout(const Duration(seconds: 10));

      if (resp.statusCode != 200) {
        throw Exception('Impossible de vérifier les mises à jour (HTTP ${resp.statusCode}).');
      }

      final data = jsonDecode(utf8.decode(resp.bodyBytes, allowMalformed: true))
          as Map<String, dynamic>;

      final rawTag = (data['tag_name'] ?? '').toString().trim();
      final latestVersion = rawTag.replaceFirst(RegExp(r'^[vV]'), '');
      final title = (data['name'] ?? rawTag).toString().trim();
      final body = (data['body'] ?? '').toString().trim();
      final htmlUrl = (data['html_url'] ?? releasesPageUrl).toString().trim();

      final hasUpdate =
          latestVersion.isNotEmpty && isVersionNewer(latestVersion, currentVersion);

      return AppUpdateInfo(
        currentVersion: currentVersion,
        latestVersion: latestVersion.isNotEmpty ? latestVersion : currentVersion,
        releaseTag: rawTag.isNotEmpty ? rawTag : 'v$currentVersion',
        releaseTitle: title.isNotEmpty ? title : 'Version $latestVersion',
        releaseNotes: body,
        releaseUrl: htmlUrl.isNotEmpty ? htmlUrl : releasesPageUrl,
        hasUpdate: hasUpdate,
      );
    } finally {
      if (client == null) {
        httpClient.close();
      }
    }
  }

  /// Silent background check used on HomeScreen startup; returns null on any error.
  static Future<AppUpdateInfo?> checkForUpdateSilently({
    http.Client? client,
    String? currentVersionOverride,
  }) async {
    try {
      return await checkForUpdate(
        client: client,
        currentVersionOverride: currentVersionOverride,
      );
    } catch (_) {
      return null;
    }
  }

  /// Opens the GitHub Release page directly in the phone's browser.
  static Future<bool> openReleasePage([String? url]) async {
    final target = (url != null && url.trim().isNotEmpty) ? url.trim() : releasesPageUrl;
    return BackgroundReservationService.openUrl(target);
  }
}
