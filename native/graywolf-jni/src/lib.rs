use graywolfmodem::demod_afsk_multi::{MultiAfskDemodulator, RECOMMENDED_3DEMOD};
use graywolfmodem::types::{DEFAULT_BAUD, DEFAULT_MARK_FREQ, DEFAULT_SPACE_FREQ};

const SYMBOL_WINDOW_COUNT: u64 = 3;

struct DecoderState {
    demod: MultiAfskDemodulator,
}

impl DecoderState {
    fn new(sample_rate_hz: u32) -> Self {
        let mut demod = MultiAfskDemodulator::new(
            sample_rate_hz,
            DEFAULT_BAUD,
            DEFAULT_MARK_FREQ,
            DEFAULT_SPACE_FREQ,
            0,
            &RECOMMENDED_3DEMOD,
        );

        // Graywolf's default 110-sample dedup window is tuned for 44.1 kHz.
        // Keep the same three-symbol semantic at every production input rate.
        demod.set_window_samples(dedup_window_samples(sample_rate_hz));

        Self { demod }
    }

    fn process(&mut self, samples: &[i16]) -> Vec<Vec<u8>> {
        for &sample in samples {
            self.demod.process_sample(sample as i32);
        }
        self.demod
            .take_frames()
            .into_iter()
            .map(|frame| frame.data)
            .collect()
    }
}

fn dedup_window_samples(sample_rate_hz: u32) -> u64 {
    let numerator = SYMBOL_WINDOW_COUNT * sample_rate_hz as u64;
    ((numerator + DEFAULT_BAUD as u64 - 1) / DEFAULT_BAUD as u64).max(1)
}

#[cfg(target_os = "android")]
mod android_jni {
    use super::DecoderState;
    use graywolfmodem::types::{MAX_SAMPLES_PER_SEC, MIN_SAMPLES_PER_SEC};
    use jni::errors::{Result, ThrowRuntimeExAndDefault};
    use jni::objects::{JObject, JShortArray};
    use jni::strings::JNIString;
    use jni::sys::{jint, jlong, jobjectArray};
    use jni::{Env, EnvUnowned};
    use std::collections::HashMap;
    use std::panic::{catch_unwind, AssertUnwindSafe};
    use std::sync::atomic::{AtomicI64, Ordering};
    use std::sync::{Mutex, OnceLock};

    static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);
    static DECODERS: OnceLock<Mutex<HashMap<i64, DecoderState>>> = OnceLock::new();

    fn decoders() -> &'static Mutex<HashMap<i64, DecoderState>> {
        DECODERS.get_or_init(|| Mutex::new(HashMap::new()))
    }

    fn throw(env: &mut Env<'_>, class: &str, message: &str) -> Result<()> {
        let class = env.find_class(JNIString::from(class))?;
        env.throw_new(class, JNIString::from(message))
    }

    #[no_mangle]
    pub extern "system" fn Java_org_aprsdroid_app_audio_GraywolfNative_nativeCreate(
        mut env: EnvUnowned<'_>,
        _this: JObject<'_>,
        sample_rate_hz: jint,
    ) -> jlong {
        env.with_env(|env| -> Result<jlong> {
            if sample_rate_hz < MIN_SAMPLES_PER_SEC as jint
                || sample_rate_hz > MAX_SAMPLES_PER_SEC as jint
            {
                throw(
                    env,
                    "java/lang/IllegalArgumentException",
                    "Graywolf sample rate is outside the supported range",
                )?;
                return Ok(0);
            }

            let state = match catch_unwind(AssertUnwindSafe(|| DecoderState::new(sample_rate_hz as u32))) {
                Ok(state) => state,
                Err(_) => {
                    throw(
                        env,
                        "java/lang/IllegalStateException",
                        "Graywolf decoder initialization panicked",
                    )?;
                    return Ok(0);
                }
            };

            let handle = NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);
            let mut guard = decoders().lock().unwrap_or_else(|poisoned| poisoned.into_inner());
            guard.insert(handle, state);
            Ok(handle as jlong)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
    }

    #[no_mangle]
    pub extern "system" fn Java_org_aprsdroid_app_audio_GraywolfNative_nativeProcess(
        mut env: EnvUnowned<'_>,
        _this: JObject<'_>,
        handle: jlong,
        samples: JShortArray<'_>,
        offset: jint,
        length: jint,
    ) -> jobjectArray {
        env.with_env(|env| -> Result<jobjectArray> {
            if handle <= 0 || offset < 0 || length < 0 {
                throw(
                    env,
                    "java/lang/IllegalArgumentException",
                    "Invalid Graywolf decoder handle or PCM range",
                )?;
                return Ok(std::ptr::null_mut());
            }

            let array_length = samples.len(env)?;
            if offset as usize > array_length || length as usize > array_length - offset as usize {
                throw(
                    env,
                    "java/lang/IndexOutOfBoundsException",
                    "PCM range exceeds the supplied ShortArray",
                )?;
                return Ok(std::ptr::null_mut());
            }

            let mut pcm = vec![0i16; length as usize];
            samples.get_region(env, offset, &mut pcm)?;

            let mut guard = decoders().lock().unwrap_or_else(|poisoned| poisoned.into_inner());
            let Some(state) = guard.get_mut(&(handle as i64)) else {
                drop(guard);
                throw(
                    env,
                    "java/lang/IllegalStateException",
                    "Graywolf decoder handle is closed or unknown",
                )?;
                return Ok(std::ptr::null_mut());
            };
            let frames = match catch_unwind(AssertUnwindSafe(|| state.process(&pcm))) {
                Ok(frames) => frames,
                Err(_) => {
                    guard.remove(&(handle as i64));
                    drop(guard);
                    throw(
                        env,
                        "java/lang/IllegalStateException",
                        "Graywolf decoder processing panicked; decoder was discarded",
                    )?;
                    return Ok(std::ptr::null_mut());
                }
            };
            drop(guard);

            let byte_array_class = env.find_class(jni::jni_str!("[B"))?;
            let output = env.new_object_array(frames.len() as jint, byte_array_class, JObject::null())?;
            for (index, frame) in frames.iter().enumerate() {
                let byte_array = env.byte_array_from_slice(frame)?;
                output.set_element(env, index, &byte_array)?;
                env.delete_local_ref(byte_array);
            }
            Ok(output.into_raw())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
    }

    #[no_mangle]
    pub extern "system" fn Java_org_aprsdroid_app_audio_GraywolfNative_nativeDestroy(
        _env: EnvUnowned<'_>,
        _this: JObject<'_>,
        handle: jlong,
    ) {
        if handle <= 0 {
            return;
        }
        let mut guard = decoders().lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.remove(&(handle as i64));
    }
}

#[cfg(test)]
mod tests {
    use super::{dedup_window_samples, DecoderState};
    use std::f64::consts::TAU;

    const BAUD: u32 = 1_200;
    const MARK_HZ: f64 = 1_200.0;
    const SPACE_HZ: f64 = 2_200.0;
    const PCM_AMPLITUDE: f64 = 24_000.0;
    const IC705_SAMPLES_PER_PACKET: usize = 0xf0;
    const AUDIO_RECORD_BUFFER_SAMPLES: usize = 8192;

    #[test]
    fn synthetic_12khz_ax25_round_trip() {
        assert_eq!(30, dedup_window_samples(12_000));
        assert_round_trip(
            12_000,
            IC705_SAMPLES_PER_PACKET,
            b">GRAYWOLF 12K SYNTHETIC LOOPBACK",
        );
    }

    #[test]
    fn synthetic_11025hz_ax25_round_trip() {
        assert_eq!(28, dedup_window_samples(11_025));
        assert_round_trip(
            11_025,
            AUDIO_RECORD_BUFFER_SAMPLES,
            b">GRAYWOLF 11025HZ MICROPHONE LOOPBACK",
        );
    }

    #[test]
    fn synthetic_8khz_ax25_round_trip() {
        assert_eq!(20, dedup_window_samples(8_000));
        assert_round_trip(
            8_000,
            AUDIO_RECORD_BUFFER_SAMPLES,
            b">GRAYWOLF 8KHZ SCO LOOPBACK",
        );
    }

    #[test]
    fn synthetic_12khz_fragmented_stream_round_trip() {
        assert_round_trip(
            12_000,
            37,
            b">GRAYWOLF 12K FRAGMENTED STREAM",
        );
    }

    #[test]
    fn synthetic_12khz_impaired_channel_round_trip() {
        let expected = build_ax25_ui_frame(
            "N0CALL",
            "APRS",
            b">GRAYWOLF 12K IMPAIRED CHANNEL",
        );
        let mut pcm = synthesize_bell202_with_levels(&expected, 12_000, 20_000.0, 11_000.0);
        add_deterministic_channel_impairments(&mut pcm);
        assert_pcm_round_trip(
            expected,
            12_000,
            IC705_SAMPLES_PER_PACKET,
            pcm,
        );
    }

    fn assert_round_trip(sample_rate_hz: u32, chunk_samples: usize, payload: &[u8]) {
        let expected = build_ax25_ui_frame("N0CALL", "APRS", payload);
        let pcm = synthesize_bell202(&expected, sample_rate_hz);
        assert_pcm_round_trip(expected, sample_rate_hz, chunk_samples, pcm);
    }

    fn assert_pcm_round_trip(
        expected: Vec<u8>,
        sample_rate_hz: u32,
        chunk_samples: usize,
        pcm: Vec<i16>,
    ) {
        assert!(!pcm.is_empty());
        assert!(chunk_samples > 0);

        let mut decoder = DecoderState::new(sample_rate_hz);
        let mut decoded = Vec::new();
        for chunk in pcm.chunks(chunk_samples) {
            decoded.extend(decoder.process(chunk));
        }

        assert_eq!(vec![expected], decoded);
    }

    fn build_ax25_ui_frame(source: &str, destination: &str, payload: &[u8]) -> Vec<u8> {
        let mut frame = Vec::with_capacity(16 + payload.len());
        frame.extend_from_slice(&encode_address(destination, 0, false));
        frame.extend_from_slice(&encode_address(source, 0, true));
        frame.push(0x03); // UI frame
        frame.push(0xf0); // no layer 3
        frame.extend_from_slice(payload);
        frame
    }

    fn encode_address(callsign: &str, ssid: u8, last: bool) -> [u8; 7] {
        assert!(callsign.len() <= 6);
        assert!(ssid <= 15);

        let mut out = [b' ' << 1; 7];
        for (index, byte) in callsign.as_bytes().iter().enumerate() {
            out[index] = byte.to_ascii_uppercase() << 1;
        }
        out[6] = 0x60 | ((ssid & 0x0f) << 1) | u8::from(last);
        out
    }

    fn synthesize_bell202(frame: &[u8], sample_rate_hz: u32) -> Vec<i16> {
        synthesize_bell202_with_levels(
            frame,
            sample_rate_hz,
            PCM_AMPLITUDE,
            PCM_AMPLITUDE,
        )
    }

    fn synthesize_bell202_with_levels(
        frame: &[u8],
        sample_rate_hz: u32,
        mark_amplitude: f64,
        space_amplitude: f64,
    ) -> Vec<i16> {
        let mut framed = frame.to_vec();
        let fcs = ax25_fcs(frame);
        framed.extend_from_slice(&fcs.to_le_bytes());

        let mut bits = Vec::new();
        append_flags(&mut bits, 40);
        append_stuffed_lsb_bits(&mut bits, &framed);
        append_flags(&mut bits, 6);

        let silence_samples = (sample_rate_hz / 25) as usize; // 40 ms
        let mut pcm = vec![0i16; silence_samples];
        let mut mark = true;
        let mut phase = 0.0f64;
        let mut sample_remainder = 0u32;

        for bit in bits {
            if bit == 0 {
                mark = !mark;
            }
            let (frequency, amplitude) = if mark {
                (MARK_HZ, mark_amplitude)
            } else {
                (SPACE_HZ, space_amplitude)
            };
            let step = TAU * frequency / sample_rate_hz as f64;

            // Preserve the exact 1200-baud average even when sample_rate/baud is
            // fractional (8 kHz and 11.025 kHz microphone/SCO paths).
            sample_remainder += sample_rate_hz;
            let samples_this_bit = sample_remainder / BAUD;
            sample_remainder %= BAUD;
            assert!(samples_this_bit > 0);

            for _ in 0..samples_this_bit {
                pcm.push((phase.sin() * amplitude).round() as i16);
                phase += step;
                if phase >= TAU {
                    phase -= TAU;
                }
            }
        }

        pcm.extend(std::iter::repeat_n(0i16, silence_samples));
        pcm
    }

    fn add_deterministic_channel_impairments(pcm: &mut [i16]) {
        // Fixed pseudo-random noise makes the test deterministic while covering
        // several common radio/audio-path degradations at once: DC offset,
        // mark/space level imbalance from the synthesizer, clipping, and noise.
        let mut state = 0x5a17_2d3cu32;
        for sample in pcm {
            state = state
                .wrapping_mul(1_664_525)
                .wrapping_add(1_013_904_223);
            let noise = (((state >> 16) & 0x07ff) as i32) - 1024;
            let value = *sample as i32 + 600 + noise;
            *sample = value.clamp(-16_500, 16_500) as i16;
        }
    }

    fn append_flags(bits: &mut Vec<u8>, count: usize) {
        for _ in 0..count {
            append_lsb_byte(bits, 0x7e);
        }
    }

    fn append_lsb_byte(bits: &mut Vec<u8>, byte: u8) {
        for shift in 0..8 {
            bits.push((byte >> shift) & 1);
        }
    }

    fn append_stuffed_lsb_bits(bits: &mut Vec<u8>, bytes: &[u8]) {
        let mut consecutive_ones = 0;
        for &byte in bytes {
            for shift in 0..8 {
                let bit = (byte >> shift) & 1;
                bits.push(bit);
                if bit == 1 {
                    consecutive_ones += 1;
                    if consecutive_ones == 5 {
                        bits.push(0);
                        consecutive_ones = 0;
                    }
                } else {
                    consecutive_ones = 0;
                }
            }
        }
    }

    fn ax25_fcs(bytes: &[u8]) -> u16 {
        let mut crc = 0xffffu16;
        for &byte in bytes {
            let mut value = byte;
            for _ in 0..8 {
                let mix = (crc ^ value as u16) & 1;
                crc >>= 1;
                if mix != 0 {
                    crc ^= 0x8408;
                }
                value >>= 1;
            }
        }
        crc ^ 0xffff
    }
}
