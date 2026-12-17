"""Run under dbus-run-session with a synthetic NetworkManager and private IPC."""
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import time

import dbus
import dbus.service
from dbus.mainloop.glib import DBusGMainLoop
from gi.repository import GLib

NM = "org.freedesktop.NetworkManager"
ROOT = "/org/freedesktop/NetworkManager"
SETTINGS = NM + ".Settings"
PATH = dbus.ObjectPath(ROOT)
OTHER = dbus.ObjectPath(ROOT + "/Alternative")
DEVICE = NM + ".Device"
WIFI = DEVICE + ".Wireless"
AP = NM + ".AccessPoint"


class Network(dbus.service.Object):
    scans = 0
    switches = 0

    @dbus.service.method(WIFI, in_signature="a{sv}")
    def RequestScan(self, options):
        assert not options
        self.scans += 1

    @dbus.service.method(NM, in_signature="ooo", out_signature="o")
    def ActivateConnection(self, profile, device, ap):
        assert (profile, device, ap) == (OTHER, PATH, OTHER)
        self.switches += 1
        return OTHER

    @dbus.service.method(NM, out_signature="ao")
    def GetDevices(self):
        return [PATH]

    @dbus.service.method(SETTINGS, out_signature="ao")
    def ListConnections(self):
        return [PATH, OTHER]

    @dbus.service.method(SETTINGS + ".Connection", out_signature="a{sa{sv}}")
    def GetSettings(self):
        if self.__dbus_object_path__ == OTHER:
            return {"connection": {"uuid": "fixture-alt", "id": "alternative"},
                    "802-11-wireless": {"ssid": dbus.ByteArray(b"alternative")}}
        return {"connection": {"uuid": "fixture", "id": "test"},
                "802-11-wireless": {"ssid": dbus.ByteArray(b"test")}}

    @dbus.service.method(dbus.PROPERTIES_IFACE, in_signature="s", out_signature="a{sv}")
    def GetAll(self, interface):
        alternative = self.__dbus_object_path__ == OTHER
        return {
            DEVICE: {"DeviceType": dbus.UInt32(2), "ActiveConnection": PATH},
            WIFI: {"ActiveAccessPoint": PATH, "AccessPoints": dbus.Array([PATH, OTHER], "o")},
            NM + ".Connection.Active": {"Connection": PATH},
            AP: {"Ssid": dbus.ByteArray(b"alternative" if alternative else b"test"),
                 "HwAddress": "02:00:00:00:00:02" if alternative else "02:00:00:00:00:01",
                 "Strength": dbus.Byte(80 if alternative else 10), "Frequency": dbus.UInt32(2412),
                 "Flags": dbus.UInt32(0), "LastSeen": dbus.Int32(int(time.monotonic()))}
        }.get(interface, {})

    @dbus.service.method(dbus.PROPERTIES_IFACE, in_signature="ss", out_signature="v")
    def Get(self, interface, name):
        return self.GetAll(interface)[name]


DBusGMainLoop(set_as_default=True)
bus = dbus.SessionBus()
name = dbus.service.BusName(NM, bus, do_not_queue=True)
network = Network(name, ROOT)
alternative = Network(name, OTHER)
settings = Network(name, ROOT + "/Settings")
with tempfile.TemporaryDirectory() as tmp:
    config = Path(tmp, "roam", "config.toml")
    config.parent.mkdir()
    config.write_text('responsiveness = "high"\neligible_profiles = ["fixture-alt"]\n')
    env = dict(os.environ, DBUS_SYSTEM_BUS_ADDRESS=os.environ["DBUS_SESSION_BUS_ADDRESS"],
               XDG_RUNTIME_DIR=tmp, XDG_CONFIG_HOME=tmp)
    with subprocess.Popen(["target/debug/roamd"], env=env) as daemon:
        try:
            deadline = time.monotonic() + 25
            while time.monotonic() < deadline and daemon.poll() is None:
                while GLib.MainContext.default().iteration(False):
                    pass
                time.sleep(0.02)
                if not os.path.exists(tmp + "/roam.sock"):
                    continue
                with socket.socket(socket.AF_UNIX) as client:
                    client.settimeout(2)
                    client.connect(tmp + "/roam.sock")
                    client.sendall(b'{"command":"status"}\n')
                    status = json.loads(client.makefile().readline())["status"]
                if status["error"]:
                    raise RuntimeError(status["error"])
                if status["current"]:
                    assert status["current"]["profile_uuid"] == "fixture"
                    assert status["current"]["signal"] == 10
                    assert not status["current"]["eligible"]
                    if network.switches:
                        assert network.scans > 0
                        assert network.switches == 1
                        break
            else:
                raise RuntimeError("No matching status from daemon")
        finally:
            daemon.terminate()
