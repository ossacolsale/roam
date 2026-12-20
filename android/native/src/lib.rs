//! One engine per serial service worker. No raw engine handles cross JNI.
//! Only session IDs and numeric AP keys cross the boundary, never network names.
use jni::{
    objects::{JLongArray, JObject},
    sys::jlongArray,
    JNIEnv,
};
use roam_core::{
    AccessPoint, Candidate, Config, CurrentConnection, Decision, Engine, EngineState, Mode,
    Responsiveness, Snapshot,
};
use std::{cell::RefCell, panic::AssertUnwindSafe, ptr};

thread_local! {
    static SESSION: RefCell<Option<Engine>> = const { RefCell::new(None) };
}

fn quality(dbm: i64) -> Option<f32> {
    (-126..=-1)
        .contains(&dbm)
        .then(|| ((dbm + 96) * 2).clamp(0, 100) as f32)
}

fn profile(id: i64) -> Option<String> {
    (0..=i32::MAX as i64).contains(&id).then(|| id.to_string())
}

fn decision(state: i64, target: Option<Candidate>) -> Option<[i64; 3]> {
    match target {
        Some(c) => Some([state, c.profile_uuid.parse().ok()?, c.bssid.parse().ok()?]),
        None => Some([state, -1, 0]),
    }
}

// Request and response layouts are shared with Policy.kt.
fn dispatch(session: &mut Option<Engine>, input: &[i64]) -> Option<[i64; 3]> {
    match input {
        [0] => *session = None,
        [1, confirm, level, ids @ ..] if ids.len() >= 2 => {
            *session = Some(Engine::new(Config {
                mode: match confirm {
                    0 => Mode::Automatic,
                    1 => Mode::Confirm,
                    _ => return None,
                },
                responsiveness: match level {
                    0 => Responsiveness::Low,
                    1 => Responsiveness::Medium,
                    2 => Responsiveness::High,
                    _ => return None,
                },
                eligible_profiles: ids.iter().map(|&id| profile(id)).collect::<Option<_>>()?,
            }));
        }
        [2, time, id, ap, rssi, scans @ ..] if scans.len() % 4 == 0 => {
            let engine = session.as_mut()?;
            let now = u64::try_from(*time).ok()?;
            let current = if (*id, *ap, *rssi) == (-1, 0, -127) {
                None
            } else {
                let current = CurrentConnection {
                    profile_uuid: profile(*id)?,
                    ssid: vec![],
                    bssid: ap.to_string(),
                    frequency_mhz: None,
                    signal: Some(quality(*rssi)?),
                };
                if !engine.config().is_eligible(&current.profile_uuid) {
                    return None;
                }
                Some(current)
            };
            let mut access_points = Vec::new();
            for row in scans.as_chunks::<4>().0 {
                if row[0] == *id {
                    continue;
                }
                access_points.push(AccessPoint {
                    profile_uuid: profile(row[0]),
                    ssid: vec![],
                    bssid: row[1].to_string(),
                    frequency_mhz: None,
                    signal: quality(row[2]),
                    observed_at: row[3].try_into().ok()?,
                });
            }
            return match engine.evaluate_scans(&Snapshot {
                now,
                current,
                access_points,
            }) {
                Decision::Stay {
                    state, candidate, ..
                } => decision(
                    match state {
                        EngineState::Stable => 0,
                        EngineState::Degrading => 1,
                        EngineState::Seeking => 2,
                        EngineState::CandidateFound => 3,
                        EngineState::Cooldown => 4,
                        _ => return None,
                    },
                    candidate,
                ),
                Decision::AskForConfirmation(c) => decision(5, Some(c)),
                Decision::Roam(c) => decision(6, Some(c)),
            };
        }
        [3, time, yes] => {
            let candidate = session
                .as_mut()?
                .confirm(*yes == 1, (*time).try_into().ok()?);
            if *yes == 1 {
                return decision(6, Some(candidate?));
            }
        }
        [4, time] => session
            .as_mut()?
            .activation_succeeded((*time).try_into().ok()?),
        [5, time, id, ap] => session.as_mut()?.activation_failed(
            &profile(*id)?,
            &ap.to_string(),
            (*time).try_into().ok()?,
        ),
        _ => return None,
    }
    decision(0, None)
}

#[no_mangle]
pub extern "system" fn Java_it_ossacolsale_roam_Policy_exchange(
    env: JNIEnv,
    _this: JObject,
    input: JLongArray,
) -> jlongArray {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        let n = env.get_array_length(&input).ok()?;
        if !(1..=65536).contains(&n) {
            return None;
        }
        let mut data = vec![0; n as usize];
        env.get_long_array_region(&input, 0, &mut data).ok()?;
        let reply = SESSION.with(|s| dispatch(&mut s.borrow_mut(), &data))?;
        let output = env.new_long_array(3).ok()?;
        env.set_long_array_region(&output, 0, &reply).ok()?;
        Some(output.into_raw())
    }))
    .ok()
    .flatten()
    .unwrap_or(ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn monotonic_signal_and_invalid_samples() {
        assert_eq!(quality(-127), None);
        assert_eq!(quality(0), None);
        assert_eq!(quality(-82), Some(28.));
        assert_eq!(quality(-66), Some(60.));
        assert_eq!(quality(-75), Some(42.));
        assert_eq!(quality(-78), Some(36.));
        for n in -126..-1 {
            assert!(quality(n) <= quality(n + 1));
        }
    }

    #[test]
    fn cache_does_not_confirm_or_extend_stability() {
        let mut session = None;
        dispatch(&mut session, &[1, 0, 1, 1, 2]).unwrap();
        for now in 100..=130 {
            let seen = if now < 105 { 100 } else { 105 };
            let result = dispatch(&mut session, &[2, now, 1, 11, -82, 2, 22, -66, seen]).unwrap();
            assert_eq!(result[1], -1);
        }
        assert_eq!(
            dispatch(&mut session, &[2, 131, 1, 11, -82, 2, 22, -66, 131]),
            Some([6, 2, 22])
        );
        dispatch(&mut session, &[4, 132]).unwrap();
        for now in 133..=230 {
            assert_eq!(
                dispatch(&mut session, &[2, now, 2, 22, -66, 1, 11, -82, now]).unwrap()[1],
                -1
            );
        }
        dispatch(&mut session, &[0]).unwrap();
        assert!(dispatch(&mut session, &[4, 231]).is_none());
    }
}
