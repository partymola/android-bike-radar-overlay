// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * What the public report can hold is what its input can carry. A new field, or
 * a field whose type could carry more (a settings dump, a Home Assistant
 * outcome with its message and time, a file name), fails here until someone
 * has decided it belongs in a public issue and the Privacy screen says so.
 */
class PublicReportInputTest {

    @Test
    fun theInputCarriesExactlyTheseFieldsAndTypes() {
        val fields = PublicReport.Input::class.java.declaredFields
            .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
            .associate { it.name to it.genericType.typeName }
        assertEquals(
            mapOf(
                "buildStamp" to "java.lang.String",
                "androidRelease" to "java.lang.String",
                "sdkInt" to "int",
                "phoneMaker" to "java.lang.String",
                "phoneModel" to "java.lang.String",
                "setupComplete" to "boolean",
                "alertsOn" to "boolean",
                "paused" to "boolean",
                "nearbyDevicesGranted" to "boolean",
                "notificationsShown" to "boolean",
                "walkAwayNotificationShown" to "boolean",
                "overlayGranted" to "boolean",
                "locationGranted" to "boolean",
                "exactAlarmsAllowed" to "java.lang.Boolean",
                "radarPinned" to "boolean",
                "rangeOnlyStream" to "boolean",
                "radarFirmware" to "java.lang.String",
                "radarProbe" to "java.lang.String",
                "cameraProbe" to "java.lang.String",
                "legacyTally" to "java.lang.String",
                "cameraSetUp" to "boolean",
                "cameraPaired" to "java.lang.Boolean",
                "lightAutoSwitch" to "boolean",
                "eBikeDataOn" to "boolean",
                "eBikeStage" to "es.jjrh.bikeradar.EBikeStage",
                "alertVolume" to "int",
                "alertDistanceM" to "int",
                "rideEndAfterMin" to "int",
                "urgentHold" to "boolean",
                "lookahead" to "boolean",
                "reduceBurnIn" to "boolean",
                "dropAlertWithoutSpeed" to "boolean",
                "haSetUp" to "boolean",
                "haOutcomes" to "java.util.Map<es.jjrh.bikeradar.HaFamily, es.jjrh.bikeradar.HaFailure>",
                "storageAvailable" to "boolean",
                "captureLogCount" to "int",
                "crashReportCount" to "int",
                "uncleanRestarts" to "int",
                "journalLines" to "java.util.List<java.lang.String>",
                "newestCrash" to "java.lang.String",
                "knownDeviceNames" to "java.util.List<java.lang.String>",
            ),
            fields,
        )
    }
}
