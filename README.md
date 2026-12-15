# DDRPad.com USB Linux Driver

![ddrpad.com soft pad image](https://web.archive.org/web/20250921040257/https://ddrpad.com/cdn/shop/files/IMG_3266-Photoroom.png-Photoroom_941718f7-f967-47e8-9e4a-4b7160ac4cb0_480x.png?v=1746740255)

I was trying
out [this DDR Pad](https://ddrpad.com/products/stepmania-soft-pad-1) ([cache](https://web.archive.org/web/20250921040257/https://ddrpad.com/products/stepmania-soft-pad-1))
to use with Project Outfox on my SteamDeck. However, it turns out that even though its USB connector works fine with
Windows' built-in driver, Linux's driver struggles due to some "quirk" in how it communicates during initialization.

You end up seeing something like this when you use `sudo dmesg -w`:

```
[  105.071305] usb 2-2: new full-speed USB device number 3 using ohci-pci
[  105.647327] usb 2-2: New USB device found, idVendor=054c, idProduct=0268, bcdDevice= 1.00
[  105.647334] usb 2-2: New USB device strings: Mfr=1, Product=2, SerialNumber=0
[  105.647336] usb 2-2: Product: PLAYSTATION(R)3 Controller
[  105.647338] usb 2-2: Manufacturer: Sony
[  105.709795] sony 0003:054C:0268.0002: failed to retrieve feature report 0xf2 with the Sixaxis MAC address
[  105.709947] sony 0003:054C:0268.0002: hiddev96,hidraw1: USB HID v81.11 Joystick [Sony PLAYSTATION(R)3 Controller] on usb-0000:00:06.0-2/input0
[  105.709950] sony 0003:054C:0268.0002: failed to claim input
```

This is a user-space driver which:

* uses Linux `usbfs` and `libudev` (via [JavaDoesUSB](https://github.com/manuelbl/JavaDoesUSB) and JDK 23's Foreign Function & Memory API) to:
    * detect DDR pads spoofing the PlayStation 3 `054c:0268` VID:PID (while leaving genuine Sony DualShock 3 controllers untouched if `hid-sony` already initialized a kernel `input` node)
    * temporarily detach the failing `hid-sony` claim on the pad's USB interface
    * read physical inputs at the USB interrupt endpoint's native **1000 Hz (`bInterval = 1` / 1 ms)** rate across both 8-byte generic HID (**Scheme A**) and PS3 Sixaxis HID (**Scheme B**) report formats
* uses Linux's `/dev/uinput` (via [linuxio4j](https://github.com/bithatch/linuxio4j) JNA bindings) to:
    * initialize distinct virtual gamepads (`Virtual DDRPad #1`, `Virtual DDRPad #2`, ...) with unique product/version IDs and `UI_SET_PHYS` paths so multiple pads work simultaneously in Steam and Project OutFox
    * map directional arrows to face buttons (`BTN_NORTH`/`BTN_SOUTH`/`BTN_WEST`/`BTN_EAST`) to avoid the D-pad opposite-axis issue, flushing simultaneous jumps in a single atomic `SYN_REPORT` frame

## Installation (Steam Deck & Desktop Linux)

The installer sets up rootless `udev` rules (`/etc/udev/rules.d/99-ddrpad-usb-driver.rules`), a user-level `systemd` service (`~/.config/systemd/user/ddrpad-usb-driver.service`), and a self-contained runtime in `~/.local/share/ddrpad-usb-driver`—no system-wide JDK installation or `steamos-readonly disable` required, and all paths survive SteamOS updates.

### From a Release Tarball (No JDK Required)

1. Download and extract the latest `ddrpad-usb-driver-<version>-linux-x86_64.tar.gz` from [Releases](https://github.com/Devil-Boy/ddrpad-usb-driver/releases).
2. Run the installer as your regular user (e.g. `deck`):
   ```bash
   ./scripts/install.sh
   ```

### From Source

```bash
git clone https://github.com/Devil-Boy/ddrpad-usb-driver.git
cd ddrpad-usb-driver
./scripts/install.sh
```

> `./gradlew` automatically provisions JDK 23 via Foojay toolchains and bundles a minimal `jlink` runtime into `~/.local/share/ddrpad-usb-driver/runtime`.

### Checking Logs & Uninstalling

```bash
# Follow live driver logs
journalctl --user -u ddrpad-usb-driver.service -f

# Uninstall service, binaries, and udev rules
./scripts/uninstall.sh
```

## CLI Options & Diagnostics

You can run `ddrpad-usb-driver` directly or pass extra flags via `DDRPAD_EXTRA_ARGS` in `~/.config/ddrpad-usb-driver/config.env`:

```text
  -d, --debug           Enable verbose DEBUG logging
      --dump-raw        Log raw hex/binary USB input reports whenever bytes change
      --claim-all-ps3   Claim all 054c:0268 devices even if hid-sony already created
                        a working kernel input node (genuine DualShock 3 / Sixaxis)
  -v, --version         Print driver version and exit
  -h, --help            Show help message and exit
```

## Development

```bash
# Run the JUnit 5 test suite
./gradlew check

# Build the self-contained Linux x86_64 tarball (build/distributions/)
./gradlew standaloneDistTar
```

## Alternative

Instead of using this driver, you can use a Gamecube adapter ([like this one](https://www.amazon.com/gp/aw/d/B00RSXRLUE?psc=1&ref=ppx_pop_mob_b_asin_title)) and map the arrows to the a, b, x, and y buttons to avoid the "axis issue".
