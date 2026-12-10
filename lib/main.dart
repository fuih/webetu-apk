import 'dart:io';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:intl/date_symbol_data_local.dart';

import 'services/webetu_api_service.dart';
import 'services/preferences_service.dart';
import 'services/background_service.dart';
import 'screens/login_screen.dart';
import 'screens/home_screen.dart';
import 'screens/permissions_screen.dart';
import 'models/student_context.dart';

void main() async {
  WidgetsFlutterBinding.ensureInitialized();
  HttpOverrides.global = WebetuHttpOverrides();
  await initializeDateFormatting('fr_FR', null);
  await BackgroundReservationService.initialize();

  SystemChrome.setSystemUIOverlayStyle(
    const SystemUiOverlayStyle(
      statusBarColor: Colors.transparent,
      statusBarIconBrightness: Brightness.dark,
    ),
  );

  final prefsService = await PreferencesService.getInstance();
  final apiService = WebetuApiService(
    onOnouTokenRefreshed: (newToken) => prefsService.updateOnouToken(newToken),
  );

  // Self-heal periodic background schedule if user already enabled auto-reserve
  await BackgroundReservationService.ensureScheduledIfEnabled(
    prefsService.isBackgroundAutoReserveEnabled,
  );

  runApp(WebetuRestoApp(
    prefsService: prefsService,
    apiService: apiService,
  ));
}

class WebetuRestoApp extends StatelessWidget {
  final PreferencesService prefsService;
  final WebetuApiService apiService;

  const WebetuRestoApp({
    super.key,
    required this.prefsService,
    required this.apiService,
  });

  @override
  Widget build(BuildContext context) {
    const primaryTeal = Color(0xFF00796B);

    return MaterialApp(
      title: 'WebEtu Resto',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        useMaterial3: true,
        colorScheme: ColorScheme.fromSeed(
          seedColor: primaryTeal,
          primary: primaryTeal,
          secondary: const Color(0xFFF57C00), // Orange for lunch/meals
          surface: const Color(0xFFFBFBFB),
        ),
        appBarTheme: const AppBarTheme(
          centerTitle: false,
          elevation: 0,
          backgroundColor: Colors.white,
          foregroundColor: Colors.black87,
        ),
        cardTheme: CardThemeData(
          elevation: 2,
          shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
        ),
      ),
      home: SplashScreen(
        prefsService: prefsService,
        apiService: apiService,
      ),
    );
  }
}

class SplashScreen extends StatefulWidget {
  final PreferencesService prefsService;
  final WebetuApiService apiService;

  const SplashScreen({
    super.key,
    required this.prefsService,
    required this.apiService,
  });

  @override
  State<SplashScreen> createState() => _SplashScreenState();
}

class _SplashScreenState extends State<SplashScreen> {
  @override
  void initState() {
    super.initState();
    _checkAutoLogin();
  }

  Future<void> _navigateAfterAuth(StudentContext studentCtx) async {
    final hasPerms = await BackgroundReservationService.hasAllRequiredPermissions(
      widget.prefsService,
    );
    if (!mounted) return;
    Navigator.pushReplacement(
      context,
      MaterialPageRoute(
        builder: (_) => hasPerms
            ? HomeScreen(
                apiService: widget.apiService,
                prefsService: widget.prefsService,
                studentContext: studentCtx,
              )
            : PermissionsGateScreen(
                apiService: widget.apiService,
                prefsService: widget.prefsService,
                studentContext: studentCtx,
              ),
      ),
    );
  }

  Future<void> _checkAutoLogin() async {
    final remember = widget.prefsService.rememberMe;
    final user = widget.prefsService.savedUsername;
    final pass = widget.prefsService.savedPassword;

    // 1. Try to restore and validate existing active session first (avoids re-prompting 2FA).
    // If only ONOU token expired while PROGRES token is still valid, silently renews ONOU token.
    // If the phone is temporarily offline (networkError), keep the user logged in rather than
    // kicking a 2FA account back to the login screen.
    final savedProgresToken = widget.prefsService.savedProgresToken;
    final savedOnouToken = widget.prefsService.savedOnouToken;
    final savedStudentUuid = widget.prefsService.savedStudentUuid;
    final savedCtx = widget.prefsService.savedStudentContext;

    if (savedProgresToken != null &&
        savedOnouToken != null &&
        savedStudentUuid != null &&
        savedCtx != null) {
      widget.apiService.restoreSession(
        progresToken: savedProgresToken,
        onouToken: savedOnouToken,
        studentUuid: savedStudentUuid,
        studentContext: savedCtx,
        username: user,
      );

      final status = await widget.apiService.validateAndRefreshSession();
      if (status == SessionStatus.valid ||
          status == SessionStatus.refreshed ||
          status == SessionStatus.networkError) {
        if (status == SessionStatus.refreshed && widget.apiService.onouToken != null) {
          await widget.prefsService.updateOnouToken(widget.apiService.onouToken!);
        }
        await _navigateAfterAuth(savedCtx);
        return;
      }
    }

    // 2. Fallback to password re-login if session genuinely expired (works seamlessly if 2FA is off)
    if (remember && user != null && user.isNotEmpty && pass != null && pass.isNotEmpty) {
      try {
        final studentCtx = await widget.apiService.authenticate(user, pass);
        if (widget.apiService.progresToken != null &&
            widget.apiService.onouToken != null &&
            widget.apiService.studentUuid != null) {
          await widget.prefsService.saveSession(
            progresToken: widget.apiService.progresToken!,
            onouToken: widget.apiService.onouToken!,
            studentUuid: widget.apiService.studentUuid!,
            studentContext: studentCtx,
          );
        }

        await _navigateAfterAuth(studentCtx);
        return;
      } catch (_) {
        // Fallback to login screen (e.g. if 2FA code is needed or password changed)
      }
    }

    if (!mounted) return;
    Navigator.pushReplacement(
      context,
      MaterialPageRoute(
        builder: (_) => LoginScreen(
          apiService: widget.apiService,
          prefsService: widget.prefsService,
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);

    return Scaffold(
      body: Center(
        child: Column(
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            Container(
              width: 104,
              height: 104,
              decoration: BoxDecoration(
                borderRadius: BorderRadius.circular(26),
                boxShadow: [
                  BoxShadow(
                    color: theme.colorScheme.primary.withValues(alpha: 0.25),
                    blurRadius: 20,
                    offset: const Offset(0, 8),
                  ),
                ],
              ),
              child: ClipRRect(
                borderRadius: BorderRadius.circular(26),
                child: Image.asset(
                  'assets/app_logo.png',
                  fit: BoxFit.cover,
                ),
              ),
            ),
            const SizedBox(height: 20),
            Text(
              'WebEtu Resto',
              style: theme.textTheme.headlineMedium?.copyWith(
                fontWeight: FontWeight.bold,
                color: theme.colorScheme.primary,
              ),
            ),
            const SizedBox(height: 6),
            Text(
              'حجز الإطعام الجامعي',
              style: theme.textTheme.titleMedium?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              ),
            ),
            const SizedBox(height: 32),
            const SizedBox(
              width: 28,
              height: 28,
              child: CircularProgressIndicator(strokeWidth: 2.5),
            ),
          ],
        ),
      ),
    );
  }
}
