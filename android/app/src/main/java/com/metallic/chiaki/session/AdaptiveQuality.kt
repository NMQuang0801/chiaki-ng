// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.session

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.lib.ConnectVideoProfile
import com.metallic.chiaki.lib.StreamStats
import com.metallic.chiaki.lib.VideoFPSPreset
import com.metallic.chiaki.lib.VideoResolutionPreset

/**
 * Picks a stream profile from recent packet loss and the bitrate the console asks for.
 * The resolution chosen in settings is the ceiling. A profile change needs a short reconnect,
 * because Remote Play fixes the resolution when the session starts.
 */
class AdaptiveQuality(private val preferences: Preferences, private val ceiling: ConnectVideoProfile, cellular: Boolean)
{
	private val ladder = buildLadder(ceiling)
	private val memoryKey = if(cellular) "adaptive_quality_cellular" else "adaptive_quality_wifi"
	var index = preferences.adaptiveQualityHeight(memoryKey)
		?.let { height -> ladder.indexOfLast { it.height <= height } }
		?.takeIf { it >= 0 }
		?: if(cellular && ceiling.height >= 1080)
			ladder.indexOfLast { it.height <= 720 }.coerceAtLeast(0)
		else
			ladder.lastIndex
		private set

	val profile: ConnectVideoProfile get() = ladder[index]

	private var badSeconds = 0
	private var goodSeconds = 0
	private var cooldownSeconds = WARMUP_SECONDS

	/** Call about once a second. Returns the new profile when the stream should reconnect. */
	fun onStats(stats: StreamStats): ConnectVideoProfile?
	{
		if(cooldownSeconds > 0)
		{
			cooldownSeconds--
			return null
		}

		val requested = profile.bitrate
		val throttled = stats.targetBitrate > 0 && stats.targetBitrate < requested * 60 / 100
		val bad = stats.packetLoss >= 0.025 || throttled
		val good = stats.packetLoss < 0.005 && (stats.targetBitrate == 0 || stats.targetBitrate >= requested * 85 / 100)

		if(bad)
		{
			badSeconds++
			goodSeconds = 0
		}
		else if(good)
		{
			goodSeconds++
			badSeconds = 0
		}
		else
		{
			badSeconds = 0
			goodSeconds = 0
		}

		val next = when
		{
			badSeconds >= DOWNGRADE_SECONDS && index > 0 -> index - 1
			goodSeconds >= UPGRADE_SECONDS && index < ladder.lastIndex -> index + 1
			else -> return null
		}
		index = next
		badSeconds = 0
		goodSeconds = 0
		cooldownSeconds = WARMUP_SECONDS
		preferences.setAdaptiveQualityHeight(memoryKey, profile.height)
		return profile
	}

	companion object
	{
		private const val WARMUP_SECONDS = 8
		private const val DOWNGRADE_SECONDS = 4
		private const val UPGRADE_SECONDS = 20

		fun isCellular(context: Context): Boolean
		{
			val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
			val active = connectivity.activeNetwork?.let { connectivity.getNetworkCapabilities(it) } ?: return false
			if(active.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || active.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
				return false
			if(active.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
				return true
			if(!active.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
				return false
			// The VPN hides the real path. Treat it as cellular only when Wi-Fi is not connected.
			val paths = connectivity.allNetworks.mapNotNull { connectivity.getNetworkCapabilities(it) }
			val wifi = paths.any {
				it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
			}
			val cellular = paths.any {
				it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
			}
			return cellular && !wifi
		}

		private fun buildLadder(ceiling: ConnectVideoProfile): List<ConnectVideoProfile>
		{
			val fps = if(ceiling.maxFPS >= 60) VideoFPSPreset.FPS_60 else VideoFPSPreset.FPS_30
			val steps = listOf(
				360 to VideoResolutionPreset.RES_360P,
				540 to VideoResolutionPreset.RES_540P,
				720 to VideoResolutionPreset.RES_720P,
				1080 to VideoResolutionPreset.RES_1080P
			).filter { it.first <= ceiling.height }
			val profiles = steps.map { (_, preset) ->
				val base = ConnectVideoProfile.preset(preset, fps, ceiling.codec)
				base.copy(bitrate = minOf(base.bitrate, ceiling.bitrate).coerceAtLeast(2000), maxFPS = ceiling.maxFPS)
			}
			return profiles.ifEmpty { listOf(ceiling) }
		}
	}
}
