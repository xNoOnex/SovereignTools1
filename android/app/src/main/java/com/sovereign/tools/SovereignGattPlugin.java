package com.sovereign.tools;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.os.Build;
import android.os.ParcelUuid;
import android.util.Base64;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@CapacitorPlugin(
    name = "SovereignGatt",
    permissions = {
        @Permission(strings = {Manifest.permission.BLUETOOTH_ADVERTISE}, alias = "advertise"),
        @Permission(strings = {Manifest.permission.BLUETOOTH_CONNECT}, alias = "connect")
    }
)
public class SovereignGattPlugin extends Plugin {

    private BluetoothManager bluetoothManager;
    private BluetoothGattServer gattServer;
    private BluetoothLeAdvertiser advertiser;
    
    private static final UUID SERVICE_UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb");
    
    // --- BLE CHUNK REASSEMBLY ---
    // A Swarm sync ledger is far larger than one BLE MTU (~509 bytes) and
    // arrives as many small characteristic writes. We reassemble them using
    // the length-prefixed SOV1:<b64len>:<base64> framing emitted by
    // BleMeshEngine.js so arbitrary chunk boundaries are safe and multi-byte
    // UTF-8 can never be split mid-character.
    private static final String FRAME_PREFIX = "SOV1:";
    private static final int MAX_BUFFER_CHARS = 512 * 1024;
    private final Map<String, StringBuilder> rxBuffers = new ConcurrentHashMap<>();

    @PluginMethod
    public void startServer(PluginCall call) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (getPermissionState("advertise") != PermissionState.GRANTED || getPermissionState("connect") != PermissionState.GRANTED) {
                requestAllPermissions(call, "permissionCallback");
                return;
            }
        }
        executeStartServer(call);
    }

    @PermissionCallback
    private void permissionCallback(PluginCall call) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (getPermissionState("advertise") == PermissionState.GRANTED && getPermissionState("connect") == PermissionState.GRANTED) {
                executeStartServer(call);
            } else {
                call.reject("OS DENIED: BLUETOOTH_ADVERTISE or BLUETOOTH_CONNECT permission missing.");
            }
        } else {
            executeStartServer(call);
        }
    }

    @SuppressLint("MissingPermission")
    private void executeStartServer(PluginCall call) {
        try {
            bluetoothManager = (BluetoothManager) getContext().getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bluetoothManager.getAdapter();

            if (adapter == null) {
                call.reject("HARDWARE FATAL: No Bluetooth adapter found on motherboard.");
                return;
            }
            
            if (!adapter.isEnabled()) {
                call.reject("HARDWARE RESTRICTED: Bluetooth is currently turned off.");
                return;
            }
            
            // Bypassed strict multiple-advertisement check. Forcing single beacon broadcast for Samsung compatibility.

            advertiser = adapter.getBluetoothLeAdvertiser();
            if (advertiser == null) {
                 call.reject("HARDWARE RESTRICTED: Bluetooth LE Advertiser module is null.");
                 return;
            }

            gattServer = bluetoothManager.openGattServer(getContext(), gattServerCallback);
            if (gattServer == null) {
                 call.reject("OS RESTRICTED: Kernel failed to open GATT Server.");
                 return;
            }

            BluetoothGattCharacteristic characteristic = new BluetoothGattCharacteristic(
                    CHAR_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_WRITE | BluetoothGattCharacteristic.PERMISSION_READ
            );
            
            BluetoothGattService service = new BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            service.addCharacteristic(characteristic);
            gattServer.addService(service);

            AdvertiseSettings settings = new AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setConnectable(true)
                    .build();

            AdvertiseData data = new AdvertiseData.Builder()
                    .setIncludeDeviceName(false)
                    .addServiceUuid(new ParcelUuid(SERVICE_UUID))
                    .build();

            advertiser.startAdvertising(settings, data, advertiseCallback);
            call.resolve();

        } catch (Exception e) {
            call.reject("SYSTEM CRASH: " + e.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    @PluginMethod
    public void stopServer(PluginCall call) {
        if (advertiser != null) advertiser.stopAdvertising(advertiseCallback);
        if (gattServer != null) {
            gattServer.clearServices();
            gattServer.close();
        }
        rxBuffers.clear();
        call.resolve();
    }

    private final AdvertiseCallback advertiseCallback = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            super.onStartSuccess(settingsInEffect);
        }
    };

    private final BluetoothGattServerCallback gattServerCallback = new BluetoothGattServerCallback() {
        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId, BluetoothGattCharacteristic characteristic, boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
            super.onCharacteristicWriteRequest(device, requestId, characteristic, preparedWrite, responseNeeded, offset, value);
            
            if (!CHAR_UUID.equals(characteristic.getUuid())) return;
            
            // ACK first so the client's GATT stack never stalls waiting for us.
            if (responseNeeded && gattServer != null) {
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
            }
            
            handleIncomingChunk(device, value);
        }
        
        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            super.onConnectionStateChange(device, status, newState);
            if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                rxBuffers.remove(device.getAddress());
            }
        }
    };
    
    /**
     * Append an incoming ATT write to the per-device buffer and emit
     * "onSwarmPayload" once a complete SOV1 frame is reassembled.
     *
     * Frame layout: SOV1:<base64-length>:<base64 payload>
     *   - Base64 is ASCII-only (A-Z a-z 0-9 + / =) and never contains ':'.
     *   - The length header is unambiguous, so a truncated frame from a
     *     dropped connection can be safely skipped and resynced on the next
     *     SOV1: marker without losing the following frame.
     */
    private void handleIncomingChunk(BluetoothDevice device, byte[] value) {
        if (device == null || value == null || value.length == 0) return;
        
        final String deviceKey = device.getAddress();
        final StringBuilder buffer = rxBuffers.computeIfAbsent(deviceKey, k -> new StringBuilder());
        final String chunk = new String(value, StandardCharsets.UTF_8);
        
        // Prevent runaway accumulation from a peer that never finishes a frame.
        if (buffer.length() + chunk.length() > MAX_BUFFER_CHARS) {
            buffer.setLength(0);
        }
        buffer.append(chunk);
        
        // Drain as many complete frames as the buffer currently contains.
        while (buffer.length() > 0) {
            int start = buffer.indexOf(FRAME_PREFIX);
            if (start < 0) {
                buffer.setLength(0);
                return;
            }
            if (start > 0) {
                buffer.delete(0, start);
            }
            
            final int afterPrefix = FRAME_PREFIX.length();
            final int lengthColon = buffer.indexOf(":", afterPrefix);
            if (lengthColon < 0) {
                return; // Length digits incomplete — wait for more chunks
            }
            
            final int payloadLen;
            try {
                payloadLen = Integer.parseInt(buffer.substring(afterPrefix, lengthColon));
            } catch (NumberFormatException e) {
                // Corrupt header — resync after the marker and keep scanning
                buffer.delete(0, FRAME_PREFIX.length());
                continue;
            }
            if (payloadLen < 0 || payloadLen > MAX_BUFFER_CHARS) {
                buffer.delete(0, FRAME_PREFIX.length());
                continue;
            }
            
            final int frameEnd = lengthColon + 1 + payloadLen;
            if (buffer.length() < frameEnd) {
                return; // Frame still arriving
            }
            
            final String base64Payload = buffer.substring(lengthColon + 1, frameEnd);
            String decoded = null;
            try {
                byte[] bytes = Base64.decode(base64Payload, Base64.NO_WRAP);
                decoded = new String(bytes, StandardCharsets.UTF_8);
            } catch (Exception e) {
                // Bad base64 (likely a truncated previous frame) — resync
            }
            
            if (decoded == null) {
                // Delete only the marker so the next SOV1: in the buffer is found
                buffer.delete(0, FRAME_PREFIX.length());
                continue;
            }
            
            buffer.delete(0, frameEnd);
            
            final JSObject ret = new JSObject();
            ret.put("data", decoded);
            if (getActivity() != null) {
                getActivity().runOnUiThread(() -> notifyListeners("onSwarmPayload", ret));
            } else {
                notifyListeners("onSwarmPayload", ret);
            }
        }
    }
}
