package io.aimobix.vpn.ui.components

import android.content.Intent
import android.graphics.BitmapFactory
import android.util.Base64
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.mozilla.MozillaEngine
import io.aimobix.vpn.ui.theme.AimobixColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Sign in / sign up with a Firefox Account — the entry point on the home
 * screen before the server configs appear. The core runs the interactive
 * sign-in: whatever Mozilla asks for (email code, TOTP, unblock code,
 * CAPTCHA, confirmation link) is answered here; the account password is
 * never stored.
 */
@Composable
fun MozillaSignInDialog(
    visible: Boolean,
    language: AppLanguage,
    onSignedIn: () -> Unit,
    onDismiss: () -> Unit,
    onOpenBrowser: () -> Unit = {},
) {
    if (!visible) return
    val isFa = language == AppLanguage.FA
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val engine = remember { MethodRegistry.engineFor(MozillaEngine.ID) as? MozillaEngine }

    var mode by remember { mutableStateOf("home") } // "home" = two options, "manual" = form
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var signIn by remember { mutableStateOf<MozillaEngine.SignInState?>(null) }
    var answerText by remember { mutableStateOf("") }
    var lastError by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    // Poll the sign-in while the core works with Mozilla.
    LaunchedEffect(signIn?.id, signIn?.step) {
        val e = engine ?: return@LaunchedEffect
        val id = signIn?.id ?: return@LaunchedEffect
        if (id.isEmpty()) return@LaunchedEffect
        var fails = 0
        while (true) {
            val s = signIn ?: break
            if (s.id != id || s.step != "working") break
            delay(1500)
            val r = e.signInPoll(ctx, id).getOrNull()
            if (r == null) {
                fails++
                if (fails >= 3) {
                    lastError = if (isFa) "ارتباط با هسته قطع شد؛ دوباره تلاش کنید" else "Core unreachable — try again"
                    break
                }
                continue
            }
            fails = 0
            signIn = r
            if (r.isDone) {
                onSignedIn()
                break
            }
            if (r.isFailed) break
        }
    }

    // The core's step messages are English; say them the way the person
    // needs to act (wrong password, two-factor codes, unblock, CAPTCHA).
    fun stepText(s: MozillaEngine.SignInState): String = when (s.step) {
        "working" -> if (isFa) "در حال تماس با موزیلا…" else "Contacting Mozilla…"
        "need_email_code" -> if (isFa) "کد تأیید ارسال‌شده به ایمیل را وارد کنید" else "Enter the code sent to your email"
        "need_totp" -> if (isFa) "کد دو مرحله‌ای از اپلیکیشن Authenticator را وارد کنید" else "Enter the two-factor code from your authenticator app"
        "need_unblock_code" -> if (isFa) "کد رفع انسداد (unblock) ارسال‌شده به ایمیل را وارد کنید" else "Enter the unblock code from your email"
        "need_captcha" -> if (isFa) "چالش امنیتی موزیلا را حل کنید" else "Solve Mozilla's security challenge"
        "need_email_link" -> if (isFa) "لینک تأیید ارسال‌شده به ایمیل را باز کنید" else "Open the confirmation link in your email"
        else -> s.message
    }

    fun mappedError(s: MozillaEngine.SignInState): String = when (s.errorCode) {
        "wrong_password" -> if (isFa) "رمز عبور اشتباه است — دوباره وارد کنید" else "Wrong password — try again"
        "no_account" -> if (isFa) "چنین ایمیلی در موزیلا ثبت‌نام نیست" else "No Mozilla account has this email"
        "no_password" -> if (isFa) "این حساب رمز ندارد (ورود با گوگل/اپل) — از ورود وب استفاده کنید" else "This account has no password — use the web sign-in"
        "too_many_attempts" -> if (isFa) "موزیلا درخواست کرد صبر کنید — کمی بعد دوباره" else "Mozilla asks you to wait — try again shortly"
        "unblock_code_rejected" -> if (isFa) "کد رفع انسداد اشتباه بود" else "The unblock code was wrong"
        "wrong_code" -> if (isFa) "کد تأیید اشتباه است" else "The verification code is wrong"
        "wrong_totp" -> if (isFa) "کد دو مرحله‌ای اشتباه است" else "The two-factor code is wrong"
        "too_many_codes" -> if (isFa) "کد‌های اشتباه زیاد شد — ورود را دوباره شروع کنید" else "Too many wrong codes — start the sign-in again"
        "timed_out" -> if (isFa) "مهلت ورود تمام شد — دوباره تلاش کنید" else "The sign-in timed out — try again"
        "network" -> if (isFa) "دسترسی به موزیلا ممکن نشد — از ورود وب استفاده کنید" else "Mozilla could not be reached — use the web sign-in"
        "dns" -> if (isFa) "DNS جواب نداد — ورود وب را امتحان کنید" else "DNS failed — try the web sign-in"
        "blocked" -> if (isFa) "موزیلا ورود دستی را رد کرد — از ورود وب استفاده کنید" else "Mozilla refused the manual sign-in — use the web sign-in"
        "token_blocked" -> if (isFa) "موزیلا درخواست نهایی را رد کرد — از ورود وب استفاده کنید" else "Mozilla refused the final request — use the web sign-in"
        else -> s.error.ifBlank { s.step }
    }

    fun fieldBox(): Modifier = Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(12.dp))
        .background(Color.White.copy(alpha = 0.07f))
        .border(0.7.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(12.dp))
        .padding(horizontal = 12.dp, vertical = 10.dp)

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xFF141826))
                .border(0.9.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(20.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = if (isFa) "ورود / ثبت‌نام موزیلا" else "Mozilla sign in / sign up",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = AimobixColors.AmberGold,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )

            val st = signIn
            if (st == null && mode == "home") {
                // Two ways in, like the reference: the in-app browser page
                // (a real device session) or the manual email/password form.
                Text(
                    text = if (isFa) {
                        "برای اتصال به موزیلا به حساب Firefox لازم است. روش ورود را بزنید:"
                    } else {
                        "Mozilla needs a Firefox Account. Choose how to sign in:"
                    },
                    fontSize = 11.5.sp,
                    color = AimobixColors.TextSecondary,
                )
                ActionPill(
                    label = if (isFa) "ورود از طریق وب (درون برنامه)" else "Sign in with the web (in-app)",
                    color = Color(0xFF60A5FA),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenBrowser,
                )
                ActionPill(
                    label = if (isFa) "ورود دستی (ایمیل و رمز)" else "Manual sign-in (email + password)",
                    color = AimobixColors.ConnectedGreen,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { mode = "manual" },
                )
                ActionPill(
                    label = if (isFa) "انصراف" else "Cancel",
                    color = AimobixColors.ErrorRed,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onDismiss,
                )
            } else if (st == null) {
                Text(
                    text = if (isFa) {
                        "رمز هرگز ذخیره نمی‌شود. اگر کد دو مرحله‌ای خواست، همین‌جا می‌پرسیم."
                    } else {
                        "The password is never stored. Two-factor codes are asked right here."
                    },
                    fontSize = 11.5.sp,
                    color = AimobixColors.TextSecondary,
                )
                BasicTextField(
                    value = email,
                    onValueChange = { email = it },
                    singleLine = true,
                    textStyle = TextStyle(color = AimobixColors.TextPrimary, fontSize = 13.sp),
                    cursorBrush = SolidColor(AimobixColors.AmberGold),
                    modifier = fieldBox(),
                )
                BasicTextField(
                    value = password,
                    onValueChange = { password = it },
                    singleLine = true,
                    textStyle = TextStyle(color = AimobixColors.TextPrimary, fontSize = 13.sp),
                    cursorBrush = SolidColor(AimobixColors.AmberGold),
                    modifier = fieldBox(),
                )
                ActionPill(
                    label = when {
                        busy -> if (isFa) "در حال تماس با موزیلا…" else "Contacting Mozilla…"
                        else -> if (isFa) "ورود" else "Sign in"
                    },
                    color = AimobixColors.ConnectedGreen,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (busy) return@ActionPill
                        busy = true
                        scope.launch {
                            lastError = ""
                            engine?.signInStart(ctx, email.trim(), password)
                                ?.onSuccess { signIn = it; answerText = "" }
                                ?.onFailure { lastError = it.message.orEmpty() }
                            busy = false
                        }
                    },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionPill(
                        label = if (isFa) "بازگشت" else "Back",
                        color = AimobixColors.AmberGold,
                        modifier = Modifier.weight(1f),
                        onClick = { mode = "home" },
                    )
                    ActionPill(
                        label = if (isFa) "ساخت حساب جدید" else "Create account",
                        color = Color(0xFF60A5FA),
                        modifier = Modifier.weight(1f),
                        onClick = {
                            runCatching {
                                ctx.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse("https://accounts.firefox.com/signup")),
                                )
                            }
                        },
                    )
                }
                ActionPill(
                    label = if (isFa) "انصراف" else "Cancel",
                    color = AimobixColors.ErrorRed,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onDismiss,
                )
            } else {
                if (st.message.isNotBlank() || st.step.isNotBlank()) {
                    Text(text = stepText(st), fontSize = 11.5.sp, color = AimobixColors.TextSecondary, maxLines = 4)
                }
                if (st.needsAnswer) {
                    if (st.step == "need_captcha") {
                        // Only render bounded inline images supplied by the local core.
                        val captchaBitmap = remember(st.captcha) {
                            runCatching {
                                val parts = st.captcha.split(',', limit = 2)
                                require(parts.size == 2 && parts[0].startsWith("data:image/") && parts[0].endsWith(";base64"))
                                require(parts[1].length <= 1_400_000)
                                val bytes = Base64.decode(parts[1], Base64.DEFAULT)
                                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                                require(bounds.outWidth in 1..2048 && bounds.outHeight in 1..2048)
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                            }.getOrNull()
                        }
                        if (captchaBitmap != null) {
                            Image(
                                bitmap = captchaBitmap,
                                contentDescription = if (isFa) "تصویر امنیتی موزیلا" else "Mozilla CAPTCHA image",
                                modifier = Modifier.fillMaxWidth().height(110.dp).background(Color.White),
                            )
                        } else {
                            Text(
                                if (isFa) "تصویر قابل نمایش نیست؛ ورود وب را امتحان کنید" else "Image unavailable; try web sign-in",
                                color = AimobixColors.ErrorRed, fontSize = 11.sp,
                            )
                            ActionPill(
                                label = if (isFa) "ورود وب" else "Web sign-in",
                                color = Color(0xFF60A5FA),
                                modifier = Modifier.fillMaxWidth(),
                                onClick = onOpenBrowser,
                            )
                        }
                    }
                    Text(
                        text = if (isFa) "کد / چالش موزیلا:" else "Mozilla challenge:",
                        fontSize = 11.5.sp,
                        color = AimobixColors.AmberGold,
                    )
                    BasicTextField(
                        value = answerText,
                        onValueChange = { answerText = it },
                        singleLine = true,
                        textStyle = TextStyle(color = AimobixColors.TextPrimary, fontSize = 14.sp),
                        cursorBrush = SolidColor(AimobixColors.AmberGold),
                        modifier = fieldBox(),
                    )
                    ActionPill(
                        label = when {
                            busy -> if (isFa) "در حال ارسال…" else "Submitting…"
                            else -> if (isFa) "ارسال پاسخ" else "Submit"
                        },
                        color = AimobixColors.AmberGold,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (busy) return@ActionPill
                            busy = true
                            scope.launch {
                                val id = st.id
                                engine?.signInAnswer(ctx, id, answerText.trim())
                                    ?.onSuccess { signIn = it; answerText = "" }
                                    ?.onFailure { lastError = it.message.orEmpty() }
                                busy = false
                            }
                        },
                    )
                }
                if (st.isDone) {
                    Text(
                        text = if (isFa) "حساب اضافه شد ✓" else "Account added ✓",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AimobixColors.ConnectedGreen,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (st.isFailed) {
                    Text(
                        text = mappedError(st),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AimobixColors.ErrorRed,
                        maxLines = 4,
                    )
                    if (st.error.isNotBlank() && mappedError(st) != st.error) {
                        Text(
                            text = st.error,
                            fontSize = 10.sp,
                            color = AimobixColors.TextSecondary,
                            maxLines = 2,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (st.isDone) {
                        ActionPill(
                            label = if (isFa) "ادامه" else "Continue",
                            color = AimobixColors.ConnectedGreen,
                            modifier = Modifier.weight(1f),
                            onClick = onSignedIn,
                        )
                    } else if (st.isFailed) {
                        ActionPill(
                            label = if (isFa) "تلاش دوباره" else "Try again",
                            color = AimobixColors.AmberGold,
                            modifier = Modifier.weight(1f),
                            onClick = { signIn = null; lastError = "" },
                        )
                        ActionPill(
                            label = if (isFa) "انصراف" else "Cancel",
                            color = AimobixColors.ErrorRed,
                            modifier = Modifier.weight(1f),
                            onClick = onDismiss,
                        )
                    } else {
                        ActionPill(
                            label = if (isFa) "انصراف" else "Cancel",
                            color = AimobixColors.ErrorRed,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                val id = st.id
                                scope.launch {
                                    if (id.isNotEmpty()) engine?.signInCancel(ctx, id)
                                    signIn = null
                                    onDismiss()
                                }
                            },
                        )
                    }
                }
            }

            if (lastError.isNotBlank()) {
                Text(text = lastError, fontSize = 11.sp, color = AimobixColors.ErrorRed, maxLines = 4)
            }
            Spacer(modifier = Modifier.height(2.dp))
        }
    }
}
