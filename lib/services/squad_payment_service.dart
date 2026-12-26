import 'dart:async';
import 'dart:convert';
import 'package:flutter/foundation.dart';
import 'package:http/http.dart' as http;
import 'package:url_launcher/url_launcher.dart';

/// Payment verification state machine for client-side subscription upgrades.
enum PaymentVerificationState {
  idle,
  pendingVerification, // "Payment Pending Verification" with loading indicator
  verified,
  failed,
}

/// Result of SquadCo fallback verification API call.
class SquadVerifyResult {
  final bool isSuccess;
  final String transactionRef;
  final int amountKobo;
  final String email;
  final String message;

  SquadVerifyResult({
    required this.isSuccess,
    required this.transactionRef,
    required this.amountKobo,
    required this.email,
    required this.message,
  });
}

/// Service handling SquadCo payment redirection, webhook polling, and fallback verification.
class SquadPaymentService {
  static const String dailyPaymentLink = 'https://pay.squadco.com/nairaguard_plus_daily';
  static const String monthlyPaymentLink = 'https://pay.squadco.com/nairaguard_technologies';
  static const String squadVerifyBaseUrl = 'https://api.sqp.squadco.com/transaction/verify';
  static const String squadSecretKey = 'sk_46a30307bfe004139eb642f6e4d37ee7837544f8';

  static const String defaultBackendBaseUrl = 'https://api.nairaguard.ng/api/v1';

  static const int dailyPriceKobo = 20000;   // ₦200 * 100
  static const int monthlyPriceKobo = 500000; // ₦5,000 * 100

  final String backendBaseUrl;
  final http.Client client;

  final ValueNotifier<PaymentVerificationState> verificationState =
      ValueNotifier<PaymentVerificationState>(PaymentVerificationState.idle);

  final ValueNotifier<String> statusMessage = ValueNotifier<String>('');

  SquadPaymentService({
    this.backendBaseUrl = defaultBackendBaseUrl,
    http.Client? client,
  }) : client = client ?? http.Client();

  /// 1. Client-Side Behavior:
  /// When the user clicks "Pay", redirects them to https://pay.squadco.com/nairaguard_plus_daily.
  Future<bool> initiateDailyPayment({required String email, required String reference}) async {
    final uri = Uri.parse(dailyPaymentLink).replace(queryParameters: {
      'email': email,
      'amount': dailyPriceKobo.toString(),
      'reference': reference,
      'callback_url': 'nairaguard://payment-callback',
    });

    if (await canLaunchUrl(uri)) {
      final launched = await launchUrl(uri, mode: LaunchMode.externalApplication);
      return launched;
    }
    return false;
  }

  /// 2. App Return / Resume Listener:
  /// When the user returns to the app, set state to "Payment Pending Verification" with loading indicator.
  /// Polls the backend endpoint /api/v1/user/subscription-status to check if database status updated to "Plus".
  /// Strictly does NOT upgrade locally on the client.
  Future<void> onAppResumedFromPayment({
    required String reference,
    required String email,
    String plan = 'daily',
  }) async {
    if (verificationState.value == PaymentVerificationState.pendingVerification) {
      return;
    }

    verificationState.value = PaymentVerificationState.pendingVerification;
    statusMessage.value = 'Payment Pending Verification...\nPolling server to confirm webhook receipt.';

    bool isUpgraded = false;
    int attempts = 0;
    const int maxAttempts = 8;

    while (attempts < maxAttempts && !isUpgraded) {
      attempts++;

      // 1. Poll backend endpoint /api/v1/user/subscription-status
      final status = await pollSubscriptionStatus(email);
      if (status.toLowerCase() == 'plus') {
        isUpgraded = true;
        break;
      }

      // 2. Fallback Verification API:
      // If Webhook delivery is delayed (after 2 polling rounds), query Squad's GET API
      if (attempts >= 2) {
        final fallback = await verifyWithSquadFallback(reference);
        if (fallback.isSuccess && fallback.amountKobo >= dailyPriceKobo) {
          // Trigger server fallback endpoint to process transaction idempotently
          await triggerServerFallbackProcessing(reference, email);
          final refreshedStatus = await pollSubscriptionStatus(email);
          if (refreshedStatus.toLowerCase() == 'plus') {
            isUpgraded = true;
            break;
          }
        }
      }

      await Future.delayed(const Duration(milliseconds: 2500));
    }

    if (isUpgraded) {
      verificationState.value = PaymentVerificationState.verified;
      statusMessage.value = 'Payment verified! Account upgraded to NairaGuard PLUS.';
    } else {
      verificationState.value = PaymentVerificationState.failed;
      statusMessage.value =
          'Payment verification pending. If money was deducted, your account will update automatically as soon as SquadCo delivers the webhook.';
    }
  }

  /// Polls `/api/v1/user/subscription-status?email=...`
  Future<String> pollSubscriptionStatus(String email) async {
    try {
      final url = Uri.parse('$backendBaseUrl/user/subscription-status').replace(
        queryParameters: {'email': email},
      );
      final res = await client.get(url, headers: {'Accept': 'application/json'});
      if (res.statusCode == 200) {
        final data = jsonDecode(res.body) as Map<String, dynamic>;
        return data['status'] as String? ?? 'Free';
      }
    } catch (e) {
      debugPrint('[SquadPaymentService] Error polling subscription status: $e');
    }
    return 'Free';
  }

  /// Fallback Verification API:
  /// Calls Squad's official GET API endpoint (https://api.sqp.squadco.com/transaction/verify/{transaction_ref})
  Future<SquadVerifyResult> verifyWithSquadFallback(String reference) async {
    try {
      final url = Uri.parse('$squadVerifyBaseUrl/$reference');
      final res = await client.get(
        url,
        headers: {
          'Authorization': 'Bearer $squadSecretKey',
          'Accept': 'application/json',
        },
      );

      if (res.statusCode == 200) {
        final json = jsonDecode(res.body) as Map<String, dynamic>;
        final data = json['data'] as Map<String, dynamic>?;
        if (data != null) {
          final txnStatus = (data['transaction_status'] as String? ?? '').toLowerCase();
          final amount = data['transaction_amount'] as int? ?? 0;
          final verifiedEmail = data['email'] as String? ?? '';

          if (txnStatus == 'success' || txnStatus == 'approved') {
            return SquadVerifyResult(
              isSuccess: true,
              transactionRef: reference,
              amountKobo: amount,
              email: verifiedEmail,
              message: 'Verified successfully via SquadCo API.',
            );
          }
        }
      }
    } catch (e) {
      debugPrint('[SquadPaymentService] Error calling Squad verify API: $e');
    }
    return SquadVerifyResult(
      isSuccess: false,
      transactionRef: reference,
      amountKobo: 0,
      email: '',
      message: 'Failed to verify transaction with SquadCo.',
    );
  }

  /// Triggers backend fallback verification endpoint
  Future<void> triggerServerFallbackProcessing(String reference, String email) async {
    try {
      final url = Uri.parse('$backendBaseUrl/payments/fallback-verify/$reference').replace(
        queryParameters: {'email': email},
      );
      await client.get(url, headers: {'Accept': 'application/json'});
    } catch (e) {
      debugPrint('[SquadPaymentService] Server fallback processing error: $e');
    }
  }

  void reset() {
    verificationState.value = PaymentVerificationState.idle;
    statusMessage.value = '';
  }
}
