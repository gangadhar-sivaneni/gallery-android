package com.ganga.gallery

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import org.junit.Assert.assertEquals
import org.junit.Test

class NeedsVlcTest {
    private fun tracks(vararg t: Pair<String, Int>) = Tracks(
        t.map { (mime, support) ->
            Tracks.Group(TrackGroup(Format.Builder().setSampleMimeType(mime).build()), false, intArrayOf(support), booleanArrayOf(support == C.FORMAT_HANDLED))
        },
    )

    private fun needsVlc(t: Tracks) = needsVlc(t, "video/mp4")

    @Test fun onlyWhenPictureOrSoundCannotBeDecoded() {
        val ok = C.FORMAT_HANDLED; val no = C.FORMAT_UNSUPPORTED_SUBTYPE
        assertEquals(false, needsVlc(tracks("video/avc" to ok, "audio/mp4a-latm" to ok)))
        assertEquals(true, needsVlc(tracks("video/avc" to ok, "audio/ac3" to no))) // would be silent
        assertEquals(true, needsVlc(tracks("video/mpeg2" to no, "audio/mpeg" to ok))) // would be black
        assertEquals(false, needsVlc(tracks("video/avc" to ok))) // a silent MP4 is normal
        assertEquals(true, needsVlc(tracks("video/avc" to ok), "video/avi")) // ExoPlayer drops sound it doesn't know
        assertEquals(true, needsVlc(tracks("audio/mp4a-latm" to ok))) // picture dropped
        assertEquals(true, needsVlc(Tracks.EMPTY))
        assertEquals(false, needsVlc(tracks("video/avc" to ok, "audio/ac3" to no, "audio/mp4a-latm" to ok))) // a playable language exists
        assertEquals(false, needsVlc(tracks("video/avc" to C.FORMAT_EXCEEDS_CAPABILITIES))) // worth trying first
        assertEquals(false, needsVlc(tracks("video/avc" to ok, "application/pgs" to no)))
    }
}
