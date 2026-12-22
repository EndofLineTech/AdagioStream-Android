package com.adagiostream.android.service.player

import androidx.media3.session.MediaSession

/**
 * Who may connect to the playback service, to browse the library or control playback (beads_adagio-kid0).
 * Any other app is refused; it can still use the system's media controls, which are System UI's.
 *
 * - [MediaSession.ControllerInfo.isTrusted]: Android's own media-control trust. True for this app's uid (its
 *   notification and screens), the system uid, apps holding MEDIA_CONTENT_CONTROL or STATUS_BAR_SERVICE (System UI's
 *   media controls, Bluetooth headsets and car stereos via com.android.bluetooth) and apps the user gave notification
 *   access (watch companion apps such as Samsung's, and Android Auto where it has it).
 * - [ownPackage]: this app by name. Android 8.1 names the widget's play, or a headset's with the service stopped, as
 *   this app with uid -1, which Android doesn't count as trusted.
 * - [KNOWN_MEDIA_CALLERS]: Android Auto, cars, navigation and Google apps that show or browse media without that trust.
 *
 * The names are not all checked against the caller's uid: Media3 does that for its own controllers only where the
 * package can be checked, and the platform session's controllers below Android 13 are not checked by Media3 at all.
 * What keeps other apps out is that they must first get the session's token, from this service (refused here) or
 * from Android (for trusted callers only).
 */
internal fun mayConnect(controller: MediaSession.ControllerInfo, ownPackage: String): Boolean =
    controller.isTrusted || controller.packageName == ownPackage || controller.packageName in KNOWN_MEDIA_CALLERS

// ponytail: names, not signing certificates. Another app can take one of these names where the real app is not
// installed, or claim one where Media3 can't check it. Upgrade path, if more than covers and controls are ever at
// stake: UAMP's PackageValidator.
private val KNOWN_MEDIA_CALLERS = setOf(
    "com.google.android.projection.gearhead", // Android Auto (Media3's isAutoCompanionController)
    "com.android.car.media", // Android Automotive's media centre (Media3's isAutomotiveController)
    "com.android.car.carlauncher", // Android Automotive's launcher (Media3's isAutomotiveController)
    "com.google.android.carassistant", // Google Assistant on Android Automotive
    "com.google.android.googlequicksearchbox", // the Google app: Google Assistant
    "com.google.android.apps.bard", // Gemini, where it replaces Assistant
    "com.google.android.wearable.app", // Wear OS
    "com.google.android.apps.maps", // Google Maps: media controls during navigation
    "com.waze", // Waze: media controls during navigation
)
