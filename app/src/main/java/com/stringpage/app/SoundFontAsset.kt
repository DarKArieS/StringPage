@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import alphaTab.core.ecmaScript.Uint8Array
import alphaTab.synth.IAlphaSynth
import java.io.DataInputStream
import java.io.InputStream

internal object SoundFontAsset {
    // AssetManager's AssetInputStream reports the full remaining length for a packaged asset.
    fun read(asset: InputStream): ByteArray = DataInputStream(asset).use { input ->
        val size = input.available()
        require(size > 0) { appString(R.string.error_soundfont_empty) }
        val bytes = ByteArray(size)
        input.readFully(bytes)
        check(input.read() == -1) { appString(R.string.error_soundfont_length) }
        bytes
    }

    @JvmStatic
    fun load(asset: InputStream, player: IAlphaSynth) {
        player.loadSoundFont(Uint8Array(read(asset).asUByteArray()), false)
    }
}
