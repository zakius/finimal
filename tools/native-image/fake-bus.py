# Answers the two D-Bus services ScreenSaver.kt calls, so the tracing agent records the calls' reflection.
# FAKE_BUS=portal serves the portal (Inhibit + Request.Close); FAKE_BUS=screensaver serves only org.freedesktop.ScreenSaver.
import os, dbus, dbus.service, dbus.mainloop.glib
from gi.repository import GLib
dbus.mainloop.glib.DBusGMainLoop(set_as_default=True)
bus = dbus.SessionBus()
class Request(dbus.service.Object):
    @dbus.service.method("org.freedesktop.portal.Request")
    def Close(self): print("fake-bus: Close", flush=True)
class Portal(dbus.service.Object):
    @dbus.service.method("org.freedesktop.portal.Inhibit", in_signature="sua{sv}", out_signature="o")
    def Inhibit(self, window, flags, options):
        print("fake-bus: portal Inhibit", flags, dict(options), flush=True)
        Request(bus, "/org/freedesktop/portal/desktop/request/1")
        return dbus.ObjectPath("/org/freedesktop/portal/desktop/request/1")
class Saver(dbus.service.Object):
    @dbus.service.method("org.freedesktop.ScreenSaver", in_signature="ss", out_signature="u")
    def Inhibit(self, app, reason): print("fake-bus: ScreenSaver Inhibit", app, reason, flush=True); return dbus.UInt32(7)
    @dbus.service.method("org.freedesktop.ScreenSaver", in_signature="u")
    def UnInhibit(self, cookie): print("fake-bus: UnInhibit", cookie, flush=True)
if os.environ.get("FAKE_BUS", "portal") == "portal":
    name = dbus.service.BusName("org.freedesktop.portal.Desktop", bus); Portal(bus, "/org/freedesktop/portal/desktop")
else:
    name = dbus.service.BusName("org.freedesktop.ScreenSaver", bus); Saver(bus, "/org/freedesktop/ScreenSaver")
GLib.MainLoop().run()
