// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ipc

import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The contract is copyable by anyone. What implements it is not.
 *
 * `scripts/check-licence-headers.py` holds each file's header to its side, in
 * CI. Pinned here are the grant, the README, the licence text, and the set of
 * `.aidl`: a new one fails until someone puts it on a side, where the script
 * would pass it on an ordinary GPL header.
 */
class InterfaceIsPermissiveImplementationIsNotTest {

    @Test
    fun theInterfaceDefinitionsAreTheOnesListed() {
        val aidl = RepoFiles.aidlDir().listFiles { f -> f.name.endsWith(".aidl") }.orEmpty()
        assertEquals("the interface definitions moved or changed", AIDL_SOURCES, aidl.map { it.name }.sorted())
    }

    @Test
    fun theReadmeNamesEveryCopyableFileAndPointsAtTheGrant() {
        // A licence split nobody can find is one nobody can rely on.
        val readme = RepoFiles.repoFile("README.md").readText()

        assertTrue("the README no longer names the contract's licence", readme.contains(PERMISSIVE))
        for (name in PERMISSIVE_SOURCES + AIDL_SOURCES) {
            assertTrue("the README does not name $name as copyable", readme.contains(name))
        }
        assertTrue(
            "the README should point at the additional permission, which covers writing a " +
                "consumer rather than copying our files",
            readme.contains(GRANT_FILE),
        )
    }

    @Test
    fun theGrantNamesTheSameFilesItIsGrantingOver() {
        // The operative legal document hard-codes the paths, so a rename has to
        // reach it too: the headers, the README and the list above all have
        // checks.
        // Whitespace collapsed, because the grant is hard-wrapped prose and the
        // qualifier below straddles a line break.
        val grant = RepoFiles.repoFile(GRANT_FILE).readText().replace(Regex("\\s+"), " ")

        for (name in PERMISSIVE_SOURCES + AIDL_SOURCES) {
            assertTrue("$GRANT_FILE grants over no file called $name", grant.contains(name))
        }
        assertTrue(
            "the grant has lost the qualifier that keeps it off an app which also embeds our " +
                "GPL code, which is the one phrase in it that must survive a rewrite",
            grant.contains("incorporates no part of this program other than the interface files"),
        )
    }

    @Test
    fun theApacheTextIsShippedAndIsTheRealThing() {
        // Six files are published under it, and a fork or a from-source build
        // redistributing them cannot comply without the text. `isFile` alone
        // would pass on a truncated stub.
        val text = RepoFiles.repoFile("LICENSES/Apache-2.0.txt").readText()

        assertTrue("the repo ships no copy of $PERMISSIVE", text.contains("Apache License"))
        assertTrue("the licence text is truncated", text.contains("END OF TERMS AND CONDITIONS"))
        assertTrue(
            "the grant of patent rights is missing, so this is not the whole licence",
            text.contains("Grant of Patent License"),
        )
        // A floor as well as the phrases, or a stub carrying just those three
        // passes. The canonical text is 202 lines and is immutable, so this
        // cannot drift.
        assertEquals("the licence text is not the canonical 202 lines", 202, text.trimEnd().lines().size)
    }

    private companion object {
        const val PERMISSIVE = "Apache-2.0"
        const val GRANT_FILE = "additional-permission.txt"

        val PERMISSIVE_SOURCES = listOf(
            "RadarContract.kt",
            "RadarStateParcel.kt",
            "RadarVehicleParcel.kt",
        )

        val AIDL_SOURCES = listOf(
            "IRadarListener.aidl",
            "IRadarService.aidl",
            "RadarStateParcel.aidl",
        )
    }
}
