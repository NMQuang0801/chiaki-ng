// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.stream

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Matrix
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.*
import android.view.*
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.metallic.chiaki.R
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.common.ext.viewModelFactory
import com.metallic.chiaki.databinding.ActivityStreamBinding
import com.metallic.chiaki.lib.ConnectInfo
import com.metallic.chiaki.lib.ConnectVideoProfile
import com.metallic.chiaki.lib.ControllerState
import com.metallic.chiaki.session.*
import com.metallic.chiaki.touchcontrols.DefaultTouchControlsFragment
import com.metallic.chiaki.touchcontrols.TouchControlsFragment
import com.metallic.chiaki.touchcontrols.TouchpadOnlyFragment
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

private sealed class DialogContents
private object StreamQuitDialog: DialogContents()
private object CreateErrorDialog: DialogContents()
private object PinRequestDialog: DialogContents()

class StreamActivity : AppCompatActivity()
{
	companion object
	{
		const val EXTRA_CONNECT_INFO = "connect_info"
		private const val HIDE_UI_TIMEOUT_MS = 2000L
		private const val GOTO_BED_QUIT_TIMEOUT_MS = 3000L
	}

	private lateinit var viewModel: StreamViewModel
	private lateinit var binding: ActivityStreamBinding
	private lateinit var insetsController: WindowInsetsControllerCompat

	private val uiVisibilityHandler = Handler(Looper.getMainLooper())

	override fun onCreate(savedInstanceState: Bundle?)
	{
		super.onCreate(savedInstanceState)

		val connectInfo = IntentCompat.getParcelableExtra(intent, EXTRA_CONNECT_INFO, ConnectInfo::class.java)
		if(connectInfo == null)
		{
			finish()
			return
		}

		viewModel = ViewModelProvider(this, viewModelFactory {
			StreamViewModel(application, connectInfo)
		})[StreamViewModel::class.java]

		viewModel.input.observe(this)

		binding = ActivityStreamBinding.inflate(layoutInflater)
		setContentView(binding.root)

		WindowCompat.setDecorFitsSystemWindows(window, false)
		insetsController = WindowCompat.getInsetsController(window, window.decorView)
		insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

		ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
			val systemBars = insets.isVisible(WindowInsetsCompat.Type.systemBars())
			if(systemBars)
				showOverlay()
			else
				hideOverlay()
			insets
		}

		viewModel.onScreenControlsEnabled.observe(this, Observer {
			if(binding.onScreenControlsSwitch.isChecked != it)
				binding.onScreenControlsSwitch.isChecked = it
			if(binding.onScreenControlsSwitch.isChecked)
				binding.touchpadOnlySwitch.isChecked = false
		})
		binding.onScreenControlsSwitch.setOnCheckedChangeListener { _, isChecked ->
			viewModel.setOnScreenControlsEnabled(isChecked)
			showOverlay()
		}

		viewModel.touchpadOnlyEnabled.observe(this, Observer {
			if(binding.touchpadOnlySwitch.isChecked != it)
				binding.touchpadOnlySwitch.isChecked = it
			if(binding.touchpadOnlySwitch.isChecked)
				binding.onScreenControlsSwitch.isChecked = false
		})
		binding.touchpadOnlySwitch.setOnCheckedChangeListener { _, isChecked ->
			viewModel.setTouchpadOnlyEnabled(isChecked)
			showOverlay()
		}

		binding.displayModeToggle.addOnButtonCheckedListener { _, _, _ ->
			adjustStreamViewAspect()
			showOverlay()
		}

		binding.gotoBedButton.setOnClickListener { confirmGotoBed() }

		//viewModel.session.attachToTextureView(textureView)
		viewModel.session.attachToSurfaceView(binding.surfaceView)
		viewModel.session.state.observe(this, Observer { this.stateChanged(it) })
		adjustStreamViewAspect()

		val preferences = Preferences(this)
		if(preferences.adaptiveQuality)
		{
			adaptiveQuality = AdaptiveQuality(preferences, connectInfo.videoProfile, AdaptiveQuality.isCellular(this))
			viewModel.session.connectInfo = connectInfo.copy(videoProfile = adaptiveQuality!!.profile)
		}
		feedback = ControllerFeedback(this, preferences).also {
			viewModel.session.feedbackCallback = it::onEvent
		}

		usbDualSenseEnabled = preferences.usbDualSenseEnabled
		usbHapticsEnabled = preferences.usbHapticsEnabled
		audioManager.registerAudioDeviceCallback(audioDeviceCallback, uiVisibilityHandler)
		val usbFilter = IntentFilter().apply {
			addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
			addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
		}
		ContextCompat.registerReceiver(this, usbReceiver, usbFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
		// Permission was already asked for before starting the stream, don't ask again if it was denied.
		DualSenseUsb.find(usbManager)?.let { connectUsbDualSense(it, requestPermission = false) }
	}

	private var adaptiveQuality: AdaptiveQuality? = null
	private val qualityTick = object: Runnable
	{
		override fun run()
		{
			val adaptive = adaptiveQuality ?: return
			if(viewModel.session.state.value != StreamStateConnected)
				return
			val stats = viewModel.session.streamStats()
			val next = stats?.let { adaptive.onStats(it) }
			if(next != null)
				applyAdaptiveProfile(next)
			else
				uiVisibilityHandler.postDelayed(this, 1000)
		}
	}

	private fun applyAdaptiveProfile(profile: ConnectVideoProfile)
	{
		val previousHeight = viewModel.session.connectInfo.videoProfile.height
		uiVisibilityHandler.removeCallbacks(qualityTick)
		val label = "${profile.height}p"
		Toast.makeText(
			this,
			getString(if(profile.height < previousHeight) R.string.toast_adaptive_quality_down else R.string.toast_adaptive_quality_up, label),
			Toast.LENGTH_SHORT
		).show()
		viewModel.session.shutdown()
		viewModel.session.connectInfo = viewModel.session.connectInfo.copy(videoProfile = profile)
		viewModel.session.resume()
	}

	private var feedback: ControllerFeedback? = null
	private var usbDualSenseEnabled = false
	private var usbHapticsEnabled = false
	private var dualSenseUsb: DualSenseUsb? = null
	private var hapticsAudio: DualSenseHapticsAudio? = null
	private val usbManager by lazy { getSystemService(USB_SERVICE) as UsbManager }
	private val audioManager by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }

	// The controller's USB audio device shows up a moment after the USB device itself
	private val audioDeviceCallback = object: AudioDeviceCallback()
	{
		override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = openHapticsAudio()

		override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>)
		{
			val device = hapticsAudio?.device ?: return
			if(removedDevices.any { it.id == device.id })
				closeHapticsAudio()
		}
	}

	private fun openHapticsAudio()
	{
		val controller = dualSenseUsb ?: return
		if(!usbHapticsEnabled || hapticsAudio != null)
			return
		val audio = DualSenseHapticsAudio.open(this) ?: return
		hapticsAudio = audio
		feedback?.hapticsAudio = audio
		controller.audioHaptics = true
		viewModel.session.hapticsRaw = true
	}

	private fun closeHapticsAudio()
	{
		val audio = hapticsAudio ?: return
		hapticsAudio = null
		viewModel.session.hapticsRaw = false
		dualSenseUsb?.audioHaptics = false
		feedback?.hapticsAudio = null
		audio.close()
	}

	private val usbReceiver = object: BroadcastReceiver()
	{
		override fun onReceive(context: Context, intent: Intent)
		{
			val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java) ?: return
			if(!DualSenseUsb.isDualSense(device))
				return
			when(intent.action)
			{
				UsbManager.ACTION_USB_DEVICE_ATTACHED -> connectUsbDualSense(device, requestPermission = true)
				UsbManager.ACTION_USB_DEVICE_DETACHED ->
					if(dualSenseUsb?.device?.deviceName == device.deviceName)
						closeUsbDualSense()
			}
		}
	}

	private fun connectUsbDualSense(device: UsbDevice, requestPermission: Boolean)
	{
		if(!usbDualSenseEnabled || dualSenseUsb != null || isDestroyed)
			return
		if(!usbManager.hasPermission(device))
		{
			if(requestPermission)
				DualSenseUsb.requestPermission(this, device) { granted ->
					if(granted)
						connectUsbDualSense(device, requestPermission = false)
				}
			return
		}
		val controller = DualSenseUsb.open(usbManager, device) { state ->
			uiVisibilityHandler.post {
				if(dualSenseUsb != null)
					viewModel.input.usbControllerState = state
			}
		}
		if(controller == null)
		{
			Toast.makeText(this, R.string.toast_usb_dualsense_failed, Toast.LENGTH_LONG).show()
			return
		}
		dualSenseUsb = controller
		feedback?.usbController = controller
		viewModel.input.usbMotion = true
		openHapticsAudio()
		Toast.makeText(this, R.string.toast_usb_dualsense_connected, Toast.LENGTH_SHORT).show()
	}

	private fun closeUsbDualSense()
	{
		val controller = dualSenseUsb ?: return
		closeHapticsAudio()
		dualSenseUsb = null
		feedback?.usbController = null
		controller.close()
		viewModel.input.usbMotion = false
		viewModel.input.usbControllerState = ControllerState()
	}

	private val controlsJobs = mutableListOf<Job>()
	private val touchControllerStates = mutableMapOf<TouchControlsFragment, ControllerState>()

	override fun onAttachFragment(fragment: Fragment)
	{
		super.onAttachFragment(fragment)
		if(fragment is TouchControlsFragment)
		{
			// Both touch fragments live in the layout at once, so each needs its own collector.
			controlsJobs += fragment.controllerState
				.onEach {
					touchControllerStates[fragment] = it
					viewModel.input.touchControllerState =
						touchControllerStates.values.fold(ControllerState()) { acc, state -> acc or state }
				}
				.launchIn(lifecycleScope)
			fragment.onScreenControlsEnabled = viewModel.onScreenControlsEnabled
			if(fragment is TouchpadOnlyFragment)
				fragment.touchpadOnlyEnabled = viewModel.touchpadOnlyEnabled
		}
	}

	override fun onResume()
	{
		super.onResume()
		hideSystemUI()
	}

	// Keep streaming while only partially covered, e.g. by the USB permission dialog
	override fun onStart()
	{
		super.onStart()
		viewModel.session.resume()
	}

	override fun onStop()
	{
		super.onStop()
		uiVisibilityHandler.removeCallbacks(qualityTick)
		viewModel.session.pause()
	}

	override fun onDestroy()
	{
		super.onDestroy()
		uiVisibilityHandler.removeCallbacks(gotoBedQuitRunnable)
		uiVisibilityHandler.removeCallbacks(qualityTick)
		controlsJobs.forEach { it.cancel() }
		controlsJobs.clear()
		if(feedback != null)
		{
			unregisterReceiver(usbReceiver)
			audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
			viewModel.session.feedbackCallback = null
			closeUsbDualSense()
			feedback?.close()
			feedback = null
		}
	}

	private fun reconnect()
	{
		viewModel.session.shutdown()
		viewModel.session.resume()
	}

	private var gotoBedRequested = false
	private val gotoBedQuitRunnable = Runnable { finish() }

	private fun confirmGotoBed()
	{
		if(viewModel.session.state.value != StreamStateConnected)
		{
			Toast.makeText(this, R.string.toast_goto_bed_not_connected, Toast.LENGTH_SHORT).show()
			return
		}
		MaterialAlertDialogBuilder(this)
			.setTitle(R.string.alert_title_goto_bed)
			.setMessage(R.string.alert_message_goto_bed)
			.setPositiveButton(R.string.action_goto_bed_confirm) { _, _ -> gotoBed() }
			.setNegativeButton(R.string.action_goto_bed_cancel, null)
			.show()
			.getButton(DialogInterface.BUTTON_NEGATIVE)
			.requestFocus()
	}

	// The command is queued, so let the console end the session instead of stopping it right away.
	private fun gotoBed()
	{
		if(!viewModel.session.gotoBed())
		{
			Toast.makeText(this, R.string.toast_goto_bed_not_connected, Toast.LENGTH_SHORT).show()
			return
		}
		gotoBedRequested = true
		Toast.makeText(this, R.string.toast_goto_bed_sent, Toast.LENGTH_LONG).show()
		uiVisibilityHandler.postDelayed(gotoBedQuitRunnable, GOTO_BED_QUIT_TIMEOUT_MS)
	}

	private val hideSystemUIRunnable = Runnable { hideSystemUI() }

	private fun showOverlay()
	{
		binding.overlay.isVisible = true
		binding.overlay.animate()
			.alpha(1.0f)
			.setListener(object: AnimatorListenerAdapter()
			{
				override fun onAnimationEnd(animation: Animator)
				{
					binding.overlay.alpha = 1.0f
				}
			})
		uiVisibilityHandler.removeCallbacks(hideSystemUIRunnable)
		uiVisibilityHandler.postDelayed(hideSystemUIRunnable, HIDE_UI_TIMEOUT_MS)
	}

	private fun hideOverlay()
	{
		binding.overlay.animate()
			.alpha(0.0f)
			.setListener(object: AnimatorListenerAdapter()
			{
				override fun onAnimationEnd(animation: Animator)
				{
					binding.overlay.isGone = true
				}
			})
	}

	override fun onWindowFocusChanged(hasFocus: Boolean)
	{
		super.onWindowFocusChanged(hasFocus)
		if(hasFocus)
			hideSystemUI()
	}

	private fun hideSystemUI()
	{
		insetsController.hide(WindowInsetsCompat.Type.systemBars())
	}

	private var dialogContents: DialogContents? = null
	private var dialog: AlertDialog? = null
		set(value)
		{
			field = value
			if(value == null)
				dialogContents = null
		}

	private fun stateChanged(state: StreamState)
	{
		binding.progressBar.visibility = if(state == StreamStateConnecting) View.VISIBLE else View.GONE

		when(state)
		{
			is StreamStateQuit ->
			{
				if(!state.reason.isError && viewModel.session.session != null)
				{
					// A replaced session can report Stopped after the next one has already started.
				}
				else if(gotoBedRequested)
					finish()
				else if(dialogContents != StreamQuitDialog)
				{
					if(state.reason.isError)
					{
						dialog?.dismiss()
						val reasonStr = state.reasonString
						val dialog = MaterialAlertDialogBuilder(this)
							.setMessage(getString(R.string.alert_message_session_quit, state.reason.toString())
									+ (if(reasonStr != null) "\n$reasonStr" else ""))
							.setPositiveButton(R.string.action_reconnect) { _, _ ->
								dialog = null
								reconnect()
							}
							.setOnCancelListener {
								dialog = null
								finish()
							}
							.setNegativeButton(R.string.action_quit_session) { _, _ ->
								dialog = null
								finish()
							}
							.create()
						dialogContents = StreamQuitDialog
						dialog.show()
					}
					else
						finish()
				}
			}

			is StreamStateCreateError ->
			{
				if(dialogContents != CreateErrorDialog)
				{
					dialog?.dismiss()
					val dialog = MaterialAlertDialogBuilder(this)
						.setMessage(getString(R.string.alert_message_session_create_error, state.error.errorCode.toString()))
						.setOnDismissListener {
							dialog = null
							finish()
						}
						.setNegativeButton(R.string.action_quit_session) { _, _ -> }
						.create()
					dialogContents = CreateErrorDialog
					dialog.show()
				}
			}

			is StreamStateLoginPinRequest ->
			{
				if(dialogContents != PinRequestDialog)
				{
					dialog?.dismiss()

					val view = layoutInflater.inflate(R.layout.dialog_login_pin, null)
					val pinEditText = view.findViewById<EditText>(R.id.pinEditText)

					val dialog = MaterialAlertDialogBuilder(this)
						.setMessage(
							if(state.pinIncorrect)
								R.string.alert_message_login_pin_request_incorrect
							else
								R.string.alert_message_login_pin_request)
						.setView(view)
						.setPositiveButton(R.string.action_login_pin_connect) { _, _ ->
							dialog = null
							viewModel.session.setLoginPin(pinEditText.text.toString())
						}
						.setOnCancelListener {
							dialog = null
							finish()
						}
						.setNegativeButton(R.string.action_quit_session) { _, _ ->
							dialog = null
							finish()
						}
						.create()
					dialogContents = PinRequestDialog
					dialog.show()
				}
			}
			StreamStateConnected ->
			{
				if(adaptiveQuality != null)
				{
					uiVisibilityHandler.removeCallbacks(qualityTick)
					uiVisibilityHandler.postDelayed(qualityTick, 1000)
				}
			}
			else ->{}
		}
	}

	private fun adjustTextureViewAspect(textureView: TextureView)
	{
		val trans = TextureViewTransform(viewModel.session.connectInfo.videoProfile, textureView)
		val resolution = trans.resolutionFor(TransformMode.fromButton(binding.displayModeToggle.checkedButtonId))
		Matrix().also {
			textureView.getTransform(it)
			it.setScale(resolution.width / trans.viewWidth, resolution.height / trans.viewHeight)
			it.postTranslate((trans.viewWidth - resolution.width) * 0.5f, (trans.viewHeight - resolution.height) * 0.5f)
			textureView.setTransform(it)
		}
	}

	private fun adjustSurfaceViewAspect()
	{
		val videoProfile = viewModel.session.connectInfo.videoProfile
		binding.aspectRatioLayout.aspectRatio = videoProfile.width.toFloat() / videoProfile.height.toFloat()
		binding.aspectRatioLayout.mode = TransformMode.fromButton(binding.displayModeToggle.checkedButtonId)
	}

	private fun adjustStreamViewAspect() = adjustSurfaceViewAspect()

	override fun dispatchKeyEvent(event: KeyEvent) = viewModel.input.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
	override fun onGenericMotionEvent(event: MotionEvent) = viewModel.input.onGenericMotionEvent(event) || super.onGenericMotionEvent(event)
}

enum class TransformMode
{
	FIT,
	STRETCH,
	ZOOM;

	companion object
	{
		fun fromButton(displayModeButtonId: Int)
			= when (displayModeButtonId)
			{
				R.id.display_mode_stretch_button -> STRETCH
				R.id.display_mode_zoom_button -> ZOOM
				else -> FIT
			}
	}
}

class TextureViewTransform(private val videoProfile: ConnectVideoProfile, private val textureView: TextureView)
{
	private val contentWidth : Float get() = videoProfile.width.toFloat()
	private val contentHeight : Float get() = videoProfile.height.toFloat()
	val viewWidth : Float get() = textureView.width.toFloat()
	val viewHeight : Float get() = textureView.height.toFloat()
	private val contentAspect : Float get() =  contentHeight / contentWidth

	fun resolutionFor(mode: TransformMode): Resolution
		= when(mode)
		{
			TransformMode.STRETCH -> strechedResolution
			TransformMode.ZOOM -> zoomedResolution
			TransformMode.FIT -> normalResolution
		}

	private val strechedResolution get() = Resolution(viewWidth, viewHeight)

	private val zoomedResolution get() =
		if(viewHeight > viewWidth * contentAspect)
		{
			val zoomFactor = viewHeight / contentHeight
			Resolution(contentWidth * zoomFactor, viewHeight)
		}
		else
		{
			val zoomFactor = viewWidth / contentWidth
			Resolution(viewWidth, contentHeight * zoomFactor)
		}

	private val normalResolution get() =
		if(viewHeight > viewWidth * contentAspect)
			Resolution(viewWidth, viewWidth * contentAspect)
		else
			Resolution(viewHeight / contentAspect, viewHeight)
}


data class Resolution(val width: Float, val height: Float)
