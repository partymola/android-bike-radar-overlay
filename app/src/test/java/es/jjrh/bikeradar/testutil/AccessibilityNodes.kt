// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.testutil

import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import org.robolectric.Shadows.shadowOf

/**
 * The provider an accessibility service reads [node]'s window through, with
 * accessibility on as if a screen reader were running. Node ids in the unmerged
 * tree are the provider's virtual ids, so [node] must come from that tree.
 */
fun accessibilityProvider(node: SemanticsNode): AccessibilityNodeProvider {
    val root = node.root as ViewRootForTest
    // Compose then sends events, which the platform refuses while it is off.
    shadowOf(root.view.context.getSystemService(AccessibilityManager::class.java)).setEnabled(true)
    root.forceAccessibilityForTesting(true)
    return root.view.accessibilityNodeProvider ?: error("no accessibility node provider")
}

/** The node info an accessibility service is handed for [node] alone. */
fun nodeInfo(node: SemanticsNode): AccessibilityNodeInfo = accessibilityProvider(node).createAccessibilityNodeInfo(node.id) ?: error("no node info for ${node.id}")

/**
 * The text and content description of [node] and every node under it, from the
 * node infos Compose hands an accessibility service. Walked through those infos
 * rather than the semantics tree: Compose moves a merging node's own content
 * description to a synthetic child, and `SemanticsNode.children` leaves that
 * child out. It lists what is handed over, not what TalkBack chooses to speak:
 * TalkBack 16 reads a button's synthetic child beside its label, and not a
 * slider's.
 */
fun spokenParts(node: SemanticsNode): List<String> {
    val provider = accessibilityProvider(node)
    fun walk(id: Int): List<String> {
        val info = provider.createAccessibilityNodeInfo(id) ?: return emptyList()
        val own = listOfNotNull(info.text?.toString(), info.contentDescription?.toString())
        return own + (0 until info.childCount).flatMap { walk(virtualId(info.getChild(it))) }
    }
    return walk(node.id)
}

// Both are hidden API: the id a child info was obtained for, and the virtual
// part of it.
private val sourceNodeId = AccessibilityNodeInfo::class.java.getMethod("getSourceNodeId")
private val virtualDescendantId = AccessibilityNodeInfo::class.java.getMethod("getVirtualDescendantId", Long::class.javaPrimitiveType)

private fun virtualId(info: AccessibilityNodeInfo): Int = virtualDescendantId.invoke(null, sourceNodeId.invoke(info)) as Int
