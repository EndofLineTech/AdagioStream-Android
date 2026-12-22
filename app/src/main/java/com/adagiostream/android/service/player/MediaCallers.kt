package com.adagiostream.android.service.player

import androidx.media3.session.MediaSession

/**
 * Who may connect to the playback service, to browse the library or control playback (beads_adagio-kid0).
 * Any other app is refused; it can still use the system's media controls, which are System UI's.
 *
 * - [MediaSession.ControllerInfo.isTrusted]: Android's own media-control trust. True for this app (its notification
 *   and screens), the system uid, apps holding MEDIA_CONTENT_CONTROL or STATUS_BAR_SERVICE (System UI's media
 *   controls, Bluetooth headsets and car stereos via com.android.bluetooth) and apps the user gave notification
 *   access (watch companion apps such as Samsung's, and Android Auto where it has it).
 * - [KNOWN_MEDIA_CALLERS]: Android Auto, cars and Google apps that browse media without that trust.
 *
 * Package names are safe to compare: Media3 and Android check them against the caller's uid.
 */
internal fun mayConnect(controller: MediaSession.ControllerInfo): Boolean =
    controller.isTrusted || controller.packageName in KNOWN_MEDIA_CALLERS

// ponytail: names, not signing certificates. Another app can take one of these names only where the real app is
// not installed. Upgrade path, if more than covers and controls are ever at stake: UAMP's PackageValidator.
private val KNOWN_MEDIA_CALLERS = setOf(
    "com.google.android.projection.gearhead", // Android Auto (Media3's isAutoCompanionController)
    "com.android.car.media", // Android Automotive's media centre (Media3's isAutomotiveController)
    "com.android.car.carlauncher", // Android Automotive's launcher (Media3's isAutomotiveController)
    "com.google.android.carassistant", // Google Assistant on Android Automotive
    "com.google.android.googlequicksearchbox", // the Google app: Google Assistant
    "com.google.android.wearable.app", // Wear OS
    // The platform session's controllers before Android 9, which Media3 can't name: System UI and Bluetooth.
    // Only the system hands out that session's token; other apps asking this service get refused here first.
    MediaSession.ControllerInfo.LEGACY_CONTROLLER_PACKAGE_NAME,
)
