#!/usr/bin/python3
"""Switch the laptop's built-in speaker amplifier off while headphones are plugged in.

Why: on some laptops (here: Realtek ALC283) the speaker amplifier stays powered when headphones are
in. The speakers are muted, but a powered amplifier can still let noise through. The amplifier is
controlled by the codec's EAPD bit on the speaker pin; only root may change it.

Note: written while chasing clicks that turned out to come from an audio-effects preset, not from
the amplifier. The tool works, but it is not needed for the player.

  sudo python3 speaker_amp.py status      show the card, speaker pin, jack and amplifier state
  sudo python3 speaker_amp.py off         amplifier off now (for a test; lasts until reboot/resume)
  sudo python3 speaker_amp.py on          amplifier on again
  sudo python3 speaker_amp.py install     install a small system service that keeps the amplifier
                                          off while headphones are plugged in and on otherwise
  sudo python3 speaker_amp.py uninstall   remove the service and switch the amplifier back on
  (speaker_amp.py watch is what the service runs)
"""
import fcntl
import os
import re
import select
import shutil
import struct
import subprocess
import sys
import time

VERB_WRITE = 0xC0084811            # HDA_IOCTL_VERB_WRITE
GET_EAPD, SET_EAPD = 0xF0C, 0x70C
EAPD_ON, EAPD_OFF = 0x02, 0x00
EV_SW, SW_HEADPHONE_INSERT = 5, 2
INSTALLED = '/usr/local/sbin/speaker-amp'
UNIT = '/etc/systemd/system/speaker-amp.service'
UNIT_TEXT = f'''[Unit]
Description=Keep the built-in speaker amplifier off while headphones are plugged in
After=sound.target

[Service]
ExecStart=/usr/bin/python3 {INSTALLED} watch
ExecStopPost=/usr/bin/python3 {INSTALLED} on
Restart=on-failure
RestartSec=5

[Install]
WantedBy=multi-user.target
'''


def find_card():
    """Index of the built-in analog card and the speaker pin node ids that have an amplifier switch."""
    for line in open('/proc/asound/cards'):
        m = re.match(r'\s*(\d+)\s+\[PCH\s*\]', line)
        if not m:
            continue
        n = int(m.group(1))
        path = f'/proc/asound/card{n}/codec#0'
        if not os.path.exists(path):
            continue
        pins, node, text = [], None, {}
        for l in open(path):
            m2 = re.match(r'Node (0x[0-9a-f]+) \[Pin Complex\]', l)
            if m2:
                node = int(m2.group(1), 16)
                text[node] = ''
            elif l.startswith('Node '):
                node = None
            elif node is not None:
                text[node] += l
        for nid, t in text.items():
            if re.search(r'Pin Default .*\] Speaker at Int', t) and 'EAPD' in t:
                pins.append(nid)
        return n, pins
    return None, []


def headphones_plugged(card):
    try:
        out = subprocess.run(['amixer', '-c', str(card), 'cget', "iface=CARD,name='Headphone Jack'"],
                             capture_output=True, text=True, timeout=5).stdout
        return 'values=on' in out
    except (OSError, subprocess.SubprocessError):
        return False


def verb(fd, nid, v, param=0):
    res = fcntl.ioctl(fd, VERB_WRITE, struct.pack('II', (nid << 24) | (v << 8) | param, 0))
    return struct.unpack('II', res)[1]


def open_chip(card):
    try:
        return os.open(f'/dev/snd/hwC{card}D0', os.O_RDWR)
    except PermissionError:
        sys.exit('This needs administrator rights: run it with sudo.')


def set_amp(card, pins, on):
    fd = open_chip(card)
    try:
        changed = False
        for nid in pins:
            want = EAPD_ON if on else EAPD_OFF
            cur = verb(fd, nid, GET_EAPD) & 0x02
            if cur != want:
                keep = verb(fd, nid, GET_EAPD) & ~0x02 & 0xFF
                verb(fd, nid, SET_EAPD, keep | want)
                changed = True
        return changed
    finally:
        os.close(fd)


def status(card, pins):
    print(f'card {card}, speaker pin(s): {", ".join(hex(p) for p in pins)}')
    print('headphones:', 'plugged in' if headphones_plugged(card) else 'not plugged in')
    fd = open_chip(card)
    for nid in pins:
        print(f'speaker amplifier on pin {hex(nid)}:', 'ON' if verb(fd, nid, GET_EAPD) & 0x02 else 'OFF')
    os.close(fd)


def jack_event_device():
    name, dev = None, None
    for l in open('/proc/bus/input/devices'):
        if l.startswith('N: Name='):
            name = l.split('=', 1)[1].strip().strip('"')
        elif l.startswith('H: Handlers=') and name and name.endswith('PCH Headphone'):
            m = re.search(r'event\d+', l)
            if m:
                dev = '/dev/input/' + m.group(0)
    return dev


def apply(card, pins):
    return set_amp(card, pins, on=not headphones_plugged(card))


def watch(card, pins):
    dev = jack_event_device()
    f = open(dev, 'rb', buffering=0) if dev else None
    apply(card, pins)
    while True:
        # Sleeps until the jack changes. Wakes every 30 s only to re-apply the state, because the
        # sound driver switches the amplifier back on after a suspend/resume.
        r = select.select([f], [], [], 30)[0] if f else (time.sleep(5) or [])
        if r:
            data = f.read(24)
            if len(data) == 24:
                _, _, etype, code, _ = struct.unpack('llHHi', data)
                if etype != EV_SW or code != SW_HEADPHONE_INSERT:
                    continue
            time.sleep(0.3)                      # let the driver finish its own jack handling
        apply(card, pins)


def need_root():
    if os.geteuid() != 0:
        sys.exit('This needs administrator rights: run it with sudo.')


def main():
    cmd = sys.argv[1] if len(sys.argv) > 1 else 'status'
    card, pins = find_card()
    if card is None or not pins:
        sys.exit('No built-in speaker pin with an amplifier switch found on this machine.')
    if cmd == 'status':
        status(card, pins)
    elif cmd in ('off', 'on'):
        set_amp(card, pins, on=(cmd == 'on'))
        status(card, pins)
    elif cmd == 'watch':
        watch(card, pins)
    elif cmd == 'install':
        need_root()
        shutil.copyfile(os.path.abspath(__file__), INSTALLED)      # root-owned copy, not the one in $HOME
        os.chmod(INSTALLED, 0o755)
        open(UNIT, 'w').write(UNIT_TEXT)
        subprocess.run(['systemctl', 'daemon-reload'], check=True)
        subprocess.run(['systemctl', 'enable', '--now', 'speaker-amp.service'], check=True)
        time.sleep(1)
        status(card, pins)
        print('Installed. To remove:  sudo python3', INSTALLED, 'uninstall')
    elif cmd == 'uninstall':
        need_root()
        subprocess.run(['systemctl', 'disable', '--now', 'speaker-amp.service'])
        for p in (UNIT, INSTALLED):
            if os.path.exists(p):
                os.remove(p)
        subprocess.run(['systemctl', 'daemon-reload'])
        set_amp(card, pins, on=True)
        print('Removed; speaker amplifier is on again.')
    else:
        sys.exit(__doc__)


if __name__ == '__main__':
    main()
