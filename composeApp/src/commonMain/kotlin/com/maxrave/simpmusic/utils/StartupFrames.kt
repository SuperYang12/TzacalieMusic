package com.maxrave.simpmusic.utils

import androidx.compose.runtime.withFrameNanos

suspend fun awaitInitialFrame() {
    // Let the first frame be processed before competing with it for CPU or database access.
    withFrameNanos { }
    withFrameNanos { }
}
