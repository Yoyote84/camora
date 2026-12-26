# Native USB Audio Class loopback

Camora vendors the Apache-2.0 `libuac` USB Audio Class 1.0 input driver from
[nExtCamera/libuac](https://github.com/nExtCamera/libuac), at commit
`17a6ba0a09309a6890ec338826de43a256f89813`. The library is documented and
tested by its author as the USB input implementation used by nExt Camera.

The libusb header and shared library are taken from the same
[UVCAndroid](https://github.com/shiyinghan/UVCAndroid) dependency already used
by Camora. The shared library is extracted from the resolved UVCAndroid AAR at
build time so the native loopback uses the same Android USB/libusb build as the
existing UVC backend. See `third_party/libusb/COPYING` for the LGPL-2.1 text
and `libuac/LICENSE` for the Apache-2.0 text.

On Android, Camora opens the selected capture-card device with
`UsbManager.openDevice()`, then wraps that authorised file descriptor with
`libusb_wrap_sys_device()`. It does not scan the USB bus or depend on
`AudioManager` exposing a USB input. The UAC callback feeds one PCM queue,
which fans out to the preview speaker loopback and the existing AAC encoder.
