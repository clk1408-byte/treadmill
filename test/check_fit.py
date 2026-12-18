"""Decodes the sample FIT file with an independent decoder (fitdecode) and checks what Strava will read."""
import sys

import fitdecode

path = sys.argv[1] if len(sys.argv) > 1 else "sample.fit"
msgs = {}
records = []
with fitdecode.FitReader(path, check_crc=fitdecode.CrcCheck.ENABLED) as fit:
    for frame in fit:
        if isinstance(frame, fitdecode.FitDataMessage):
            msgs.setdefault(frame.name, []).append(frame)
            if frame.name == "record":
                records.append(frame)

def val(frame, name):
    return frame.get_value(name) if frame.has_field(name) else None

fails = 0
def check(ok, what):
    global fails
    print(("ok   " if ok else "FAIL ") + what)
    if not ok:
        fails += 1

session = msgs["session"][0]
check(val(msgs["file_id"][0], "type") == "activity", "file type is activity")
check(val(session, "sport") == "running", "sport running (got %s)" % val(session, "sport"))
check(val(session, "sub_sport") == "treadmill", "sub-sport treadmill (got %s)" % val(session, "sub_sport"))
check(abs(val(session, "total_distance") - 7500) < 1, "distance 7.5 km (got %s)" % val(session, "total_distance"))
check(abs(val(session, "total_timer_time") - 2700) < 1, "moving time 45:00 (got %s)" % val(session, "total_timer_time"))
check(abs(val(session, "total_elapsed_time") - 2820) < 1, "elapsed 47:00 (got %s)" % val(session, "total_elapsed_time"))
check(val(session, "avg_heart_rate") > 140 and val(session, "max_heart_rate") == 160, "heart rate in session")
check(abs(val(session, "total_ascent") - 750) < 2, "ascent 750 m (got %s)" % val(session, "total_ascent"))
avg = val(session, "enhanced_avg_speed") or val(session, "avg_speed")
check(abs(avg - 10 / 3.6) < 0.01, "avg speed 10 km/h (got %s m/s)" % avg)
check(len(records) == 2700, "2700 records (got %d)" % len(records))
r = records[100]
check(val(r, "heart_rate") == 123, "record heart rate (got %s)" % val(r, "heart_rate"))
check(abs(val(r, "grade") - 10.0) < 0.01, "record grade 10%% (got %s)" % val(r, "grade"))
spd = val(r, "enhanced_speed") or val(r, "speed")
check(abs(spd - 10 / 3.6) < 0.01, "record speed (got %s)" % spd)
check(val(records[7], "heart_rate") is None, "missing HR left empty")
alt0 = val(records[0], "enhanced_altitude") or val(records[0], "altitude")
alt1 = val(records[-1], "enhanced_altitude") or val(records[-1], "altitude")
check(abs((alt1 - alt0) - 750) < 3, "elevation climbs ~750 m (got %.1f)" % (alt1 - alt0))
events = [(val(e, "event"), val(e, "event_type")) for e in msgs["event"]]
check(events.count(("timer", "stop_all")) == 2 and events.count(("timer", "start")) == 2, "pause recorded as timer stop/start: %s" % events)
check(val(msgs["activity"][0], "num_sessions") == 1, "activity summary present")
print("ALL FIT CHECKS PASSED" if fails == 0 else "%d FIT CHECKS FAILED" % fails)
sys.exit(1 if fails else 0)
