// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class UpdateFlowTest {
    @Test
    public void firstLineSkipsMarkdownAndBlanks() {
        assertEquals("", UpdateFlow.firstLine(null));
        assertEquals("", UpdateFlow.firstLine("\n---\n  \n"));
        assertEquals("What's new", UpdateFlow.firstLine("\r\n## **What's new**\r\n- Settings"));
    }
}
