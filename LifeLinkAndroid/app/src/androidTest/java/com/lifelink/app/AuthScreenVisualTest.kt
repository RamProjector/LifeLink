package com.lifelink.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lifelink.app.core.ui.theme.LifeLinkTheme
import com.lifelink.app.feature.auth.AuthScreen
import com.lifelink.app.feature.auth.AuthState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AuthScreenVisualTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun phoneVerificationScreenShowsPhoneAndCodeSteps() {
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme {
                    AuthScreen(
                        state = AuthState.PhoneVerificationRequired(
                            phone = "+639171234567",
                            displayName = "Test User",
                            codeSent = true,
                        ),
                        onSignIn = { _, _ -> },
                        onSignUp = { _, _, _, _ -> },
                        onPasswordReset = { },
                        onResendConfirmation = { },
                        onStartPhoneVerification = { },
                        onVerifyPhone = { _, _ -> },
                        onSignOut = { },
                        onUpdatePassword = { _, _ -> },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Verify your phone number").assertIsDisplayed()
        composeRule.onNodeWithText("Mobile number").assertIsDisplayed()
        composeRule.onNodeWithText("SMS verification code").assertIsDisplayed()
        composeRule.onNodeWithText("Verify phone").assertIsDisplayed()
    }


    @Test
    fun changingPhoneNumberInvalidatesPreviousSmsChallenge() {
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme {
                    AuthScreen(
                        state = AuthState.PhoneVerificationRequired(
                            phone = "+639171234567",
                            displayName = "Test User",
                            codeSent = true,
                        ),
                        onSignIn = { _, _ -> },
                        onSignUp = { _, _, _, _ -> },
                        onPasswordReset = { },
                        onResendConfirmation = { },
                        onStartPhoneVerification = { },
                        onVerifyPhone = { _, _ -> },
                        onSignOut = { },
                        onUpdatePassword = { _, _ -> },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("SMS verification code").assertIsDisplayed()
        composeRule.onNodeWithText("Mobile number").performTextClearance()
        composeRule.onNodeWithText("Mobile number").performTextInput("+639181112222")

        composeRule.onNodeWithText("SMS verification code").assertDoesNotExist()
        composeRule.onNodeWithText("Verify phone").assertDoesNotExist()
        composeRule.onNodeWithText("Send SMS code").assertIsDisplayed()
        composeRule.onNodeWithText("Resend SMS code").assertDoesNotExist()
    }

    @Test
    fun authScreenRendersAndCapturesVisualEvidence() {
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme {
                    AuthScreen(
                        state = AuthState.SignedOut,
                        onSignIn = { _, _ -> },
                        onSignUp = { _, _, _, _ -> },
                        onPasswordReset = { },
                        onResendConfirmation = { },
                        onStartPhoneVerification = { },
                        onVerifyPhone = { _, _ -> },
                        onSignOut = { },
                        onUpdatePassword = { _, _ -> },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("LifeLink").assertIsDisplayed()
        composeRule.onNodeWithText("Email address").assertIsDisplayed()

        org.junit.Assert.assertTrue(
            "Required authentication screenshot capture failed",
            VisualEvidence.capture("lifelink-auth-screen.png"),
        )

        composeRule.onNodeWithText("Create an account").performScrollTo().performClick()
        composeRule.onNodeWithText("Confirm password").assertIsDisplayed()
        composeRule.onNodeWithText("Full name").assertIsDisplayed()
        composeRule.onNodeWithText("Mobile number").assertIsDisplayed()
        composeRule.onNodeWithText("Create account").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithText("I agree to the LifeLink Privacy Policy and Terms and Conditions.").assertIsDisplayed()
        composeRule.onNodeWithText("Privacy Policy").performClick()
        composeRule.onNodeWithText("What this app does").assertIsDisplayed()
        composeRule.onNodeWithText("Close").performClick()
        composeRule.onNodeWithText("Terms and Conditions").performClick()
        composeRule.onNodeWithText("Emergency and medical limitation").assertIsDisplayed()
        composeRule.onNodeWithText("Close").performClick()
        composeRule.onNodeWithText("Already have an account? Sign in").performScrollTo().performClick()
        composeRule.onNodeWithText("Confirm password").assertDoesNotExist()
        composeRule.onNodeWithText("Forgot password?").performScrollTo().performClick()
        composeRule.onNodeWithText("Reset your password").assertIsDisplayed()
        composeRule.onNodeWithText("Password").assertDoesNotExist()
        composeRule.onNodeWithText("Back to sign in").performScrollTo().performClick()
        composeRule.onNodeWithText("Password").assertIsDisplayed()
    }
}
