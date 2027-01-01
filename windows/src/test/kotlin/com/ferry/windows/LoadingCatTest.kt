package com.ferry.windows

import org.junit.Assert.assertTrue
import org.junit.Test

class LoadingCatTest {
    /** A line of another length would make the cat jump about as it turns. */
    @Test fun `every picture of the cat is the same size`() =
        (LoadingCat.TURN + LoadingCat.HAPPY).forEachIndexed { i, art ->
            println(art + "\n")
            assertTrue("picture $i:\n$art", art.lines().size == 5 && art.lines().all { it.length == LoadingCat.COLUMNS })
        }
}
