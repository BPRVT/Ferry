package com.ferry.windows

import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_YUV420P
import org.bytedeco.ffmpeg.global.avutil.av_frame_alloc
import org.bytedeco.ffmpeg.global.avutil.av_frame_free
import org.bytedeco.ffmpeg.global.avutil.av_frame_get_buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import kotlin.math.abs

/** "Fill the screen": covers it, in the right shape, and only when that makes sense. */
class FillTest {

    private val surface = VideoSurface()

    @After fun stop() = surface.close()

    @Test fun `fills a laptop's screen from an iPad without changing any shape`() {
        for ((screen, video) in listOf(
            (1920 to 1200) to (1440 to 1080), (1920 to 1080) to (1440 to 1080), (2560 to 1600) to (1546 to 1080),
            (1366 to 768) to (1440 to 1080), (1920 to 1200) to (1920 to 886),   // the last one is a phone on its side
        )) {
            val (width, height) = screen
            surface.clear()
            surface.fill = true
            surface.setBounds(width, height)
            showDisc(video.first, video.second)
            val image = picture(width, height)
            listOf(1 to 1, width - 2 to 1, 1 to height - 2, width - 2 to height - 2).forEach { (x, y) ->
                assertTrue("black edge at $x,$y of $screen from $video", Color(image.getRGB(x, y)).let { it.red in 90..170 })
            }
            val across = (0 until width).filter { bright(image, it, height / 2) }
            val down = (0 until height).filter { bright(image, width / 2, it) }
            assertTrue("the disc is ${across.size}x${down.size} on $screen from $video", abs(across.size - down.size) <= 4)
            val scale = maxOf(width.toDouble() / video.first, height.toDouble() / video.second)
            assertEquals("magnified", 400 * scale, across.size.toDouble(), 5.0)
            assertEquals("centred", width / 2.0, across.average(), 3.0)
            assertEquals("centred", height / 2.0, down.average(), 3.0)
        }
    }

    @Test fun `shows everything when filling would hide most of it, and when switched off`() {
        surface.setBounds(1920, 1200)
        surface.fill = true
        showDisc(810, 1080)        // an iPad held upright
        picture(900, 1200)
        showDisc(498, 1080)        // a phone held upright
        picture(553, 1200)
        showDisc(1440, 1080)
        picture(1920, 1200)
        surface.fill = false
        picture(1600, 1200)
    }

    @Test fun `trims only what it must`() {
        assertEquals("sharper picture setting, pixel for pixel", 1920 to 1200, VideoSurface.cover(1920, 1440, 1920, 1200))
        assertEquals(1440 to 810, VideoSurface.cover(1440, 1080, 1920, 1080))
        assertNull("already fills it", VideoSurface.cover(1920, 1080, 1921, 1081))
        assertNull(VideoSurface.cover(1080, 2400, 1920, 1080))
    }

    private fun bright(image: BufferedImage, x: Int, y: Int) = Color(image.getRGB(x, y)).red > 190

    private fun picture(width: Int, height: Int): BufferedImage {
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            val image = surface.snapshot()
            if (image != null && image.width == width && image.height == height) return image
            assertTrue("wanted ${width}x$height, got ${image?.width}x${image?.height}", System.nanoTime() < deadline)
            Thread.sleep(10)
        }
    }

    /** A white disc, 400 across, in the middle of a grey picture. */
    private fun showDisc(width: Int, height: Int) {
        val frame: AVFrame = av_frame_alloc()
        frame.width(width); frame.height(height); frame.format(AV_PIX_FMT_YUV420P)
        check(av_frame_get_buffer(frame, 0) >= 0)
        for (y in 0 until height) {
            val row = ByteArray(width) { x ->
                val dx = x - width / 2.0; val dy = y - height / 2.0
                (if (dx * dx + dy * dy < 200.0 * 200.0) 235 else 126).toByte()
            }
            frame.data(0).position(y.toLong() * frame.linesize(0)).put(row, 0, width)
        }
        for (plane in 1..2) for (y in 0 until (height + 1) / 2) {
            frame.data(plane).position(y.toLong() * frame.linesize(plane)).put(ByteArray((width + 1) / 2) { 128.toByte() }, 0, (width + 1) / 2)
        }
        surface.show(frame)
        av_frame_free(frame)
    }

    private companion object { init { prepareRuntime(); com.ferry.receiver.airplay.VideoDecoder.warmUp() } }
}
