package com.musicplayer.usbexclusive.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.musicplayer.usbexclusive.R
import com.musicplayer.usbexclusive.databinding.FragmentUsbExclusiveSettingsBinding
import com.musicplayer.usbexclusive.engine.UsbExclusiveAudioEngine
import com.musicplayer.usbexclusive.model.RoutePreference
import com.musicplayer.usbexclusive.model.UsbExclusiveUiState
import com.musicplayer.usbexclusive.model.VolumeMode
import kotlinx.coroutines.launch

/**
 * 即插即用的 USB 独占输出设置页 Fragment。
 *
 * 接入方式：在宿主机 Activity/Fragment 中调用 [attachEngine] 传入引擎实例
 * （或直接继承/重写 [resolveEngine] 返回宿主机 Service 持有的引擎）。
 */
open class UsbExclusiveSettingsFragment : Fragment() {

    private var _binding: FragmentUsbExclusiveSettingsBinding? = null
    private val binding get() = _binding!!

    private var engineRef: UsbExclusiveAudioEngine? = null
    private var suppressUiEvents = false

    fun attachEngine(engine: UsbExclusiveAudioEngine) {
        engineRef = engine
        if (view != null) {
            observeEngineState(engine)
        }
    }

    protected open fun resolveEngine(): UsbExclusiveAudioEngine? = engineRef

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentUsbExclusiveSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.switchUsbExclusive.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressUiEvents) {
                resolveEngine()?.setExclusiveEnabled(isChecked)
            }
        }

        binding.btnRequestUsbPermission.setOnClickListener {
            resolveEngine()?.requestUsbPermission()
        }

        binding.rgRoutePreference.setOnCheckedChangeListener { _, checkedId ->
            if (suppressUiEvents) return@setOnCheckedChangeListener
            val pref = when (checkedId) {
                R.id.rbRouteAuto -> RoutePreference.AUTO
                R.id.rbRouteUsbDirect -> RoutePreference.USB_DIRECT
                R.id.rbRouteApi34 -> RoutePreference.OFFICIAL_BIT_PERFECT
                R.id.rbRouteAAudio -> RoutePreference.AAUDIO_EXCLUSIVE
                else -> RoutePreference.AUTO_STABLE
            }
            resolveEngine()?.setRoutePreference(pref)
        }

        binding.sliderVolume.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            val eng = resolveEngine() ?: return@addOnChangeListener
            val report = eng.uiState.value.activeReport ?: return@addOnChangeListener
            // 统一走 setUserVolume：由安全音量策略映射硬件 dB / 软件增益，绝不直接把 DAC 推到满幅
            val fraction = when (report.volumeMode) {
                VolumeMode.DAC_HARDWARE -> {
                    val info = report.hardwareVolumeInfo
                    if (!info.supported || info.maxDb <= info.minDb) return@addOnChangeListener
                    ((value - info.minDb) / (info.maxDb - info.minDb)).coerceIn(0f, 1f)
                }
                VolumeMode.SOFTWARE_FALLBACK -> value.coerceIn(0f, 1f)
                VolumeMode.SYSTEM_DEVICE_VOLUME -> return@addOnChangeListener
            }
            eng.setUserVolume(fraction)
        }

        resolveEngine()?.let { observeEngineState(it) }
    }

    private fun observeEngineState(engine: UsbExclusiveAudioEngine) {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                engine.uiState.collect { state -> render(state) }
            }
        }
    }

    private fun render(state: UsbExclusiveUiState) {
        suppressUiEvents = true
        try {
            binding.switchUsbExclusive.isChecked = state.enabled
            val rbId = when (state.routePreference) {
                RoutePreference.AUTO_STABLE -> R.id.rbRouteAutoStable
                RoutePreference.AUTO -> R.id.rbRouteAuto
                RoutePreference.USB_DIRECT -> R.id.rbRouteUsbDirect
                RoutePreference.OFFICIAL_BIT_PERFECT -> R.id.rbRouteApi34
                RoutePreference.AAUDIO_EXCLUSIVE -> R.id.rbRouteAAudio
            }
            binding.rgRoutePreference.check(rbId)
        } finally {
            suppressUiEvents = false
        }

        val dac = state.connectedDac
        binding.tvDacInfo.text = if (dac != null) {
            "DAC：${dac.productName} (${dac.vidPidHex}) | USB 权限：${if (dac.hasUsbPermission) "已授权" else "未授权"}"
        } else {
            getString(R.string.usb_excl_dac_none)
        }

        binding.btnRequestUsbPermission.visibility =
            if (state.needsUsbPermission && dac != null) View.VISIBLE else View.GONE

        val report = state.activeReport
        if (report != null) {
            binding.tvActiveRoute.text = "当前路线：${report.routeTier.displayName}"
            binding.tvActiveSpec.text = "实际输出：${report.formattedRate()} | 请求：${report.requestedSpec.label()} | ${report.actualEncodingName}"
            binding.tvBitPerfectFlags.text =
                "BIT_PERFECT：${if (report.isStrictlyBitPerfect) "是" else "否"} | " +
                    "绕过混音器：${if (report.bypassedMixer) "是" else "否"} | " +
                    "采样率跟随：${if (report.isSampleRateMatched) "匹配" else "不匹配"}"

            val notes = buildList {
                if (!state.isAudioModeCompatible && !state.audioModeNote.isNullOrBlank()) {
                    add(state.audioModeNote)
                }
                if (!report.downgradeReason.isNullOrBlank()) {
                    add("降级原因：${report.downgradeReason}")
                }
                addAll(report.warnings)
                if (!state.lastError.isNullOrBlank()) {
                    add("错误：${state.lastError}")
                }
            }
            if (notes.isNotEmpty()) {
                binding.tvCapabilityWarning.visibility = View.VISIBLE
                binding.tvCapabilityWarning.text = notes.joinToString("\n• ", prefix = "• ")
            } else {
                binding.tvCapabilityWarning.visibility = View.GONE
            }

            // 音量 UI 诚实绑定
            when (report.volumeMode) {
                VolumeMode.DAC_HARDWARE -> {
                    binding.tvVolumeMode.text = "DAC 硬件音量（${String.format("%.1f", state.volumeDb)} dB，位完美保持）"
                    binding.tvSoftwareVolWarning.visibility = View.GONE
                    val info = report.hardwareVolumeInfo
                    if (info.supported && info.maxDb > info.minDb) {
                        binding.sliderVolume.isEnabled = true
                        setSliderRangeAndValue(info.minDb, info.maxDb, state.volumeDb)
                    } else {
                        binding.sliderVolume.isEnabled = false
                    }
                }

                VolumeMode.SYSTEM_DEVICE_VOLUME -> {
                    binding.tvVolumeMode.text = "设备音量（流内无软件增益，使用手机音量键调节）"
                    binding.tvSoftwareVolWarning.visibility = View.GONE
                    binding.sliderVolume.isEnabled = false
                }

                VolumeMode.SOFTWARE_FALLBACK -> {
                    binding.tvVolumeMode.text = "软件音量回退（${(state.softwareVolumeGain * 100).toInt()}%）"
                    binding.tvSoftwareVolWarning.visibility = View.VISIBLE
                    binding.sliderVolume.isEnabled = true
                    setSliderRangeAndValue(0f, 1f, state.softwareVolumeGain)
                }
            }
        } else {
            binding.tvActiveRoute.text = if (state.enabled) "当前路线：待播放（独占已就绪）" else "当前路线：系统默认输出"
            binding.tvActiveSpec.text = "实际输出：--"
            binding.tvBitPerfectFlags.text = "BIT_PERFECT：否 | 绕过混音器：否"
            binding.tvSoftwareVolWarning.visibility = View.GONE
            binding.sliderVolume.isEnabled = false

            val notes = listOfNotNull(
                state.audioModeNote.takeIf { !state.isAudioModeCompatible },
                state.lastError
            )
            if (notes.isNotEmpty()) {
                binding.tvCapabilityWarning.visibility = View.VISIBLE
                binding.tvCapabilityWarning.text = notes.joinToString("\n")
            } else {
                binding.tvCapabilityWarning.visibility = View.GONE
            }
        }
    }

    private fun setSliderRangeAndValue(min: Float, max: Float, target: Float) {
        val slider = binding.sliderVolume
        if (max <= min) return
        val clamped = target.coerceIn(min, max)
        suppressUiEvents = true
        try {
            if (slider.valueFrom != min || slider.valueTo != max) {
                // 先临时放宽范围或直接重置，避免 Material Slider 校验旧 value 越界
                val safeMin = minOf(slider.valueFrom, min)
                val safeMax = maxOf(slider.valueTo, max)
                slider.valueFrom = safeMin
                slider.valueTo = safeMax
                slider.value = clamped
                slider.valueFrom = min
                slider.valueTo = max
            } else {
                slider.value = clamped
            }
        } finally {
            suppressUiEvents = false
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
