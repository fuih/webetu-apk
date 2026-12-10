import 'package:flutter/material.dart';

import '../models/student_context.dart';
import '../services/background_service.dart';
import '../services/preferences_service.dart';
import '../services/webetu_api_service.dart';
import 'home_screen.dart';

/// Mandatory permissions gate shown before entering [HomeScreen] whenever any
/// required Android permission (Notifications, Unrestricted Battery, and OEM AutoStart
/// on restricted devices) has not yet been granted.
class PermissionsGateScreen extends StatefulWidget {
  final WebetuApiService apiService;
  final PreferencesService prefsService;
  final StudentContext studentContext;

  const PermissionsGateScreen({
    super.key,
    required this.apiService,
    required this.prefsService,
    required this.studentContext,
  });

  @override
  State<PermissionsGateScreen> createState() => _PermissionsGateScreenState();
}

class _PermissionsGateScreenState extends State<PermissionsGateScreen>
    with WidgetsBindingObserver {
  bool _isChecking = true;
  bool _notificationsGranted = false;
  bool _batteryUnrestricted = false;
  bool _isRestrictedOem = false;
  bool _autoStartConfirmed = false;
  bool _openedAutoStartSettings = false;
  bool _requestedNotificationOnce = false;

  bool get _allGranted =>
      _notificationsGranted &&
      _batteryUnrestricted &&
      (!_isRestrictedOem || _autoStartConfirmed);

  int get _totalRequired => _isRestrictedOem ? 3 : 2;

  int get _grantedCount {
    int count = 0;
    if (_notificationsGranted) count++;
    if (_batteryUnrestricted) count++;
    if (_isRestrictedOem && _autoStartConfirmed) count++;
    return count;
  }

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _autoStartConfirmed = widget.prefsService.isOemAutoStartConfirmed;
    _refreshPermissions();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      if (_openedAutoStartSettings && !_autoStartConfirmed) {
        _markAutoStartConfirmed();
      }
      _refreshPermissions();
    }
  }

  Future<void> _markAutoStartConfirmed() async {
    await widget.prefsService.setOemAutoStartConfirmed(true);
    if (!mounted) return;
    setState(() {
      _autoStartConfirmed = true;
      _openedAutoStartSettings = false;
    });
  }

  Future<void> _refreshPermissions() async {
    try {
      final results = await Future.wait<bool>([
        BackgroundReservationService.areNotificationsEnabled(),
        BackgroundReservationService.isBatteryOptimizationIgnored(),
        BackgroundReservationService.isRestrictedOem(),
      ]);

      if (!mounted) return;
      setState(() {
        _notificationsGranted = results[0];
        _batteryUnrestricted = results[1];
        _isRestrictedOem = results[2];
        _autoStartConfirmed = widget.prefsService.isOemAutoStartConfirmed;
        _isChecking = false;
      });
    } catch (_) {
      if (mounted) setState(() => _isChecking = false);
    }
  }

  Future<void> _handleNotificationPermission() async {
    if (!_requestedNotificationOnce) {
      _requestedNotificationOnce = true;
      await BackgroundReservationService.requestNotificationPermission();
      await _refreshPermissions();
      if (_notificationsGranted) return;
    }
    // If Android already blocked runtime dialog (or user declined), jump straight to notification settings
    await BackgroundReservationService.openNotificationSettings();
  }

  Future<void> _handleBatteryPermission() async {
    await BackgroundReservationService.requestIgnoreBatteryOptimization();
    await Future.delayed(const Duration(milliseconds: 400));
    await _refreshPermissions();
  }

  Future<void> _handleAutoStartPermission() async {
    setState(() => _openedAutoStartSettings = true);
    await BackgroundReservationService.openAutoStartSettings();
  }

  void _proceedToHome() {
    if (!_allGranted) return;
    Navigator.pushReplacement(
      context,
      MaterialPageRoute(
        builder: (_) => HomeScreen(
          apiService: widget.apiService,
          prefsService: widget.prefsService,
          studentContext: widget.studentContext,
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return PopScope(
      canPop: false,
      child: Scaffold(
        backgroundColor: const Color(0xFFF8F9FA),
        body: SafeArea(
          child: _isChecking
              ? const Center(
                  child: CircularProgressIndicator(color: Color(0xFF00796B)),
                )
              : Column(
                  children: [
                    Expanded(
                      child: SingleChildScrollView(
                        padding: const EdgeInsets.fromLTRB(24, 24, 24, 16),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.center,
                          children: [
                            // App Logo
                            Container(
                              width: 76,
                              height: 76,
                              decoration: BoxDecoration(
                                borderRadius: BorderRadius.circular(20),
                                boxShadow: [
                                  BoxShadow(
                                    color: const Color(0xFF00796B).withValues(alpha: 0.22),
                                    blurRadius: 16,
                                    offset: const Offset(0, 6),
                                  ),
                                ],
                              ),
                              child: ClipRRect(
                                borderRadius: BorderRadius.circular(20),
                                child: Image.asset(
                                  'assets/app_logo.png',
                                  fit: BoxFit.cover,
                                ),
                              ),
                            ),
                            const SizedBox(height: 18),
                            const Text(
                              'CONFIGURATION OBLIGATOIRE',
                              style: TextStyle(
                                fontSize: 11,
                                fontWeight: FontWeight.bold,
                                letterSpacing: 1.0,
                                color: Color(0xFF00796B),
                              ),
                            ),
                            const SizedBox(height: 6),
                            const Text(
                              'Autorisations requises',
                              textAlign: TextAlign.center,
                              style: TextStyle(
                                fontSize: 24,
                                fontWeight: FontWeight.bold,
                                color: Color(0xFF172E2B),
                              ),
                            ),
                            const SizedBox(height: 8),
                            const Text(
                              'Pour garantir la réservation automatique de vos repas même téléphone verrouillé, accordez toutes les autorisations ci-dessous.',
                              textAlign: TextAlign.center,
                              style: TextStyle(
                                fontSize: 13,
                                color: Color(0xFF637571),
                                height: 1.4,
                              ),
                            ),
                            const SizedBox(height: 16),

                            // Progress Pill
                            Container(
                              padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 7),
                              decoration: BoxDecoration(
                                color: _allGranted
                                    ? const Color(0xFFEAF5EC)
                                    : const Color(0xFFDDF4ED),
                                borderRadius: BorderRadius.circular(20),
                              ),
                              child: Text(
                                _allGranted
                                    ? '✓ Toutes les autorisations sont actives ($_grantedCount/$_totalRequired)'
                                    : '$_grantedCount / $_totalRequired autorisations accordées',
                                style: TextStyle(
                                  fontSize: 12,
                                  fontWeight: FontWeight.w600,
                                  color: _allGranted
                                      ? const Color(0xFF2E7D32)
                                      : const Color(0xFF005D52),
                                ),
                              ),
                            ),
                            const SizedBox(height: 22),

                            // 1. Notifications Permission Card
                            _buildPermissionCard(
                              icon: Icons.notifications_active_rounded,
                              title: 'Notifications',
                              subtitle:
                                  'Indispensable pour vous confirmer chaque repas réservé et vous alerter immédiatement en cas d\'expiration de session.',
                              isGranted: _notificationsGranted,
                              buttonLabel: 'Autoriser les notifications',
                              onPressed: _handleNotificationPermission,
                            ),
                            const SizedBox(height: 12),

                            // 2. Battery Optimization Permission Card
                            _buildPermissionCard(
                              icon: Icons.battery_charging_full_rounded,
                              title: 'Arrière-plan & Batterie libre',
                              subtitle:
                                  'Empêche Android de mettre en veille la tâche automatique (toutes les 4h) et assure la réservation de vos repas à temps.',
                              isGranted: _batteryUnrestricted,
                              buttonLabel: 'Autoriser la batterie libre',
                              onPressed: _handleBatteryPermission,
                            ),

                            // 3. OEM AutoStart Permission Card (Xiaomi, Oppo, Huawei, Samsung, Vivo...)
                            if (_isRestrictedOem) ...[
                              const SizedBox(height: 12),
                              _buildPermissionCard(
                                icon: Icons.settings_power_rounded,
                                title: 'Démarrage automatique (Android / Xiaomi)',
                                subtitle:
                                    'Sur votre modèle de téléphone, activez « Démarrage automatique » / « Arrière-plan » pour WebEtu Resto afin que le système ne ferme jamais la réservation automatique.',
                                isGranted: _autoStartConfirmed,
                                grantedLabel: 'Configuré ✓',
                                buttonLabel: 'Ouvrir Démarrage auto',
                                onPressed: _handleAutoStartPermission,
                              ),
                            ],
                          ],
                        ),
                      ),
                    ),

                    // Bottom Action Bar
                    Container(
                      padding: const EdgeInsets.fromLTRB(24, 12, 24, 20),
                      decoration: const BoxDecoration(
                        color: Colors.white,
                        border: Border(top: BorderSide(color: Color(0xFFE0E7E5))),
                      ),
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          SizedBox(
                            width: double.infinity,
                            height: 50,
                            child: FilledButton.icon(
                              onPressed: _allGranted ? _proceedToHome : null,
                              style: FilledButton.styleFrom(
                                backgroundColor: const Color(0xFF00796B),
                                disabledBackgroundColor: const Color(0xFFD5DFDC),
                                disabledForegroundColor: const Color(0xFF637571),
                                shape: RoundedRectangleBorder(
                                  borderRadius: BorderRadius.circular(25),
                                ),
                              ),
                              icon: Icon(
                                _allGranted ? Icons.check_circle_rounded : Icons.lock_outline_rounded,
                                size: 20,
                              ),
                              label: Text(
                                _allGranted
                                    ? 'Continuer vers WebEtu Resto'
                                    : 'Accordez les autorisations pour continuer',
                                style: const TextStyle(
                                  fontSize: 14,
                                  fontWeight: FontWeight.bold,
                                ),
                              ),
                            ),
                          ),
                          const SizedBox(height: 6),
                          TextButton.icon(
                            onPressed: _refreshPermissions,
                            icon: const Icon(Icons.refresh_rounded, size: 16, color: Color(0xFF637571)),
                            label: const Text(
                              'Actualiser l\'état des autorisations',
                              style: TextStyle(fontSize: 12, color: Color(0xFF637571)),
                            ),
                          ),
                        ],
                      ),
                    ),
                  ],
                ),
        ),
      ),
    );
  }

  Widget _buildPermissionCard({
    required IconData icon,
    required String title,
    required String subtitle,
    required bool isGranted,
    required String buttonLabel,
    required VoidCallback onPressed,
    String grantedLabel = 'Accordée ✓',
  }) {
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: Colors.white,
        borderRadius: BorderRadius.circular(16),
        border: Border.all(
          color: isGranted ? const Color(0xFFA5D6A7) : const Color(0xFFE0E7E5),
          width: isGranted ? 1.5 : 1,
        ),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Container(
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: isGranted ? const Color(0xFFEAF5EC) : const Color(0xFFDDF4ED),
                  borderRadius: BorderRadius.circular(12),
                ),
                child: Icon(
                  isGranted ? Icons.check_rounded : icon,
                  color: isGranted ? const Color(0xFF2E7D32) : const Color(0xFF00796B),
                  size: 22,
                ),
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Text(
                  title,
                  style: const TextStyle(
                    fontSize: 15,
                    fontWeight: FontWeight.bold,
                    color: Color(0xFF172E2B),
                  ),
                ),
              ),
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
                decoration: BoxDecoration(
                  color: isGranted ? const Color(0xFFEAF5EC) : const Color(0xFFFFF3E0),
                  borderRadius: BorderRadius.circular(12),
                ),
                child: Text(
                  isGranted ? grantedLabel : 'Requis',
                  style: TextStyle(
                    fontSize: 11,
                    fontWeight: FontWeight.w600,
                    color: isGranted ? const Color(0xFF2E7D32) : const Color(0xFFE65100),
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 10),
          Text(
            subtitle,
            style: const TextStyle(
              fontSize: 12.5,
              color: Color(0xFF637571),
              height: 1.4,
            ),
          ),
          if (!isGranted) ...[
            const SizedBox(height: 12),
            SizedBox(
              width: double.infinity,
              height: 42,
              child: FilledButton(
                onPressed: onPressed,
                style: FilledButton.styleFrom(
                  backgroundColor: const Color(0xFF00796B),
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(12),
                  ),
                ),
                child: Text(
                  buttonLabel,
                  style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w600),
                ),
              ),
            ),
          ],
        ],
      ),
    );
  }
}
