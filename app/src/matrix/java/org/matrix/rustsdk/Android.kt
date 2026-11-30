package org.matrix.rustsdk

import android.content.Context

/**
 * Entry point the Matrix SDK's native library expects (JNI symbol Java_org_matrix_rustsdk_Android_init).
 * It hands the app context to rustls-platform-verifier, which checks the homeserver's HTTPS
 * certificate against Android's trust store. Without it every HTTPS request fails with
 * "Expect rustls-platform-verifier to be initialized".
 */
object Android {
    @JvmStatic
    external fun init(context: Context)
}
