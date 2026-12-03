package com.darusc.vcamdroid

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Rect
import android.hardware.camera2.CaptureRequest
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.appcompat.app.AppCompatActivity
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.darusc.vcamdroid.databinding.ActivityMainBinding
import com.darusc.vcamdroid.databinding.DialogManualConnectBinding
import com.darusc.vcamdroid.networking.ConnectionManager
import com.darusc.vcamdroid.util.Logger
import com.darusc.vcamdroid.video.Camera
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.net.Inet4Address
import java.security.Permission

class MainActivity : AppCompatActivity(), ConnectionManager.ConnectionStateCallback {

    private lateinit var viewBinding: ActivityMainBinding

    private val qrscanner = QRScanner()
    private var connectionManager = ConnectionManager.getInstance(this)
    private var camera: Camera? = null

    private var isConnecting = false

    private val TAG = "VCamdroid"

    private val ipv4Regex = Regex("""^((25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\.){3}(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)$""")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewBinding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(viewBinding.root)

        viewBinding.logReportButton.setOnClickListener {
            val intent = Intent(this, LogActivity::class.java)
            startActivity(intent)
        }

        viewBinding.manualConnectButton.setOnClickListener { showManualConnectDialog() }

        enableEdgeToEdge()
        initialize()
    }

    override fun onResume() {
        super.onResume()
        connectionManager = ConnectionManager.getInstance(this)
        if(camera != null) {
            camera!!.start(Size(1280, 720), CameraSelector.DEFAULT_BACK_CAMERA)
            connectWIFI()
        }
    }

    override fun onPause() {
        super.onPause()
        // Don't keep the port open while the app is in background.
        // It is reopened in onResume() -> connectWIFI()
        connectionManager.stopListening()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if(requestCode == 1000) {
            if(grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                initialize()
            } else {
                // If camera permission was not granted show a prompt to the user
                // to go to settings and enable the required permission

                MaterialAlertDialogBuilder(this)
                    .setTitle("Camera Permission Required")
                    .setMessage("Please enable camera permission in settings and restart the app.")
                    .setPositiveButton("Go to settings") { _, _ ->
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", packageName, null)
                        }
                        startActivity(intent)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    override fun onConnectionSuccessful(connectionMode: ConnectionManager.Mode) {
        qrscanner.stop()
        connectionManager.stopListening()
        Logger.log("MAIN", "Connection successful $connectionMode")

        val intent = Intent(this, StreamActivity::class.java)
        startActivity(intent)
    }

    override fun onConnectionFailed(connectionMode: ConnectionManager.Mode) {
        runOnUiThread {
            if (connectionMode == ConnectionManager.Mode.USB && hasWifiConnection()) {
                // If usb connection failed try again over wifi
                connectWIFI()
                Toast.makeText(this, "Connection failed. Try in WiFi mode or restart app", Toast.LENGTH_LONG).show()
            } else if (connectionMode == ConnectionManager.Mode.WIFI && hasWifiConnection()) {
                // Manual / QR connection failed: let the user try again without restarting the app
                Logger.log("MAIN", "Error: Cannot connect over WiFi")
                Toast.makeText(this, "Connection failed. Check the IP address / port and that the Windows client is running", Toast.LENGTH_LONG).show()
                connectWIFI()
            } else {
                isConnecting = false
                qrscanner.stop()
                Logger.log("MAIN", "Error: Cannot connect!")
                Toast.makeText(this, "Connection failed. Restart app to retry connecting again", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Check for CAMERA permission and request it if not granted
     */
    private fun checkPermissions(): Boolean {
        if(ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 1000)
            return false
        }

        return true
    }

    /**
     * If the required permissions are grante create the camera instance,
     * start it, and initialize the connection procedure
     */
    private fun initialize() {
        if(checkPermissions()) {
            camera = Camera(
                viewBinding.viewFinder.surfaceProvider,
                ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888,
                ::processImage,
                this,
                this
            )
            camera!!.start(Size(1280, 720), CameraSelector.DEFAULT_BACK_CAMERA)

            // Prioritize the usb connection through adb
            if (hasUsbConnection()) {
                connectUSB()
            } else if (hasWifiConnection()) {
                connectWIFI()
            }
        }
    }

    private fun processImage(imageProxy: ImageProxy) {
        // Process each incoming image from the camera
        // launchScanTask() will scan and call the callback on success
        // only if start() was called before
        qrscanner.launchScanTask(imageProxy, camera?.screenRectToImageRect(viewBinding.overlay.rect, viewBinding.overlay.size) ?: Rect()) { result ->
            runOnUiThread {
                if(result != null) {
                    qrscanner.stop()
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Connect via WiFi")
                        .setMessage("Connect to ${result.address}:${result.port}?")
                        .setPositiveButton("Connect") { _, _ ->
                            connectionManager.connect(result.address, result.port)
                        }
                        .setNegativeButton("Cancel") { _, _ -> qrscanner.start() }
                        .show()
                } else {
                    Logger.log("MAIN", "Invalid QR code")
                    Toast.makeText(this, "Invalid QR code", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun hasUsbConnection(): Boolean {
        val intent = applicationContext.registerReceiver(
            null,
            IntentFilter("android.hardware.usb.action.USB_STATE")
        )
        return intent?.getBooleanExtra("connected", false) == true
    }

    private fun hasWifiConnection(): Boolean {
        val connectivityManager = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun connectUSB() {
        connectionManager.connect(6969)
    }

    private fun connectWIFI() {
        // Start the QRScanner so it can scan the image frames received from the camera
        // Actual WIFI connection is tried only on scan success
        qrscanner.start()

        // Also wait for the PC to connect to us (IP typed in the Windows client, DroidCam style)
        connectionManager.startListening()
        updateConnectionInfo()
    }

    /**
     * IPv4 address of this phone on the WiFi network, or null if not connected to WiFi
     */
    private fun getWifiIpAddress(): String? {
        val connectivityManager = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivityManager.activeNetwork ?: return null
        val linkProperties = connectivityManager.getLinkProperties(network) ?: return null
        return linkProperties.linkAddresses
            .map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }

    private fun updateConnectionInfo() {
        val ip = getWifiIpAddress()
        viewBinding.connectionInfo.text = if (ip != null && hasWifiConnection()) {
            "WiFi IP: $ip\nPort: ${ConnectionManager.LISTEN_PORT}"
        } else {
            "Not connected to WiFi"
        }
    }

    private fun showManualConnectDialog() {
        val prefs = getSharedPreferences("manual_connect", Context.MODE_PRIVATE)
        val binding = DialogManualConnectBinding.inflate(layoutInflater)

        val phoneIp = getWifiIpAddress()
        binding.phoneAddress.text = if (phoneIp != null) "$phoneIp : ${ConnectionManager.LISTEN_PORT}" else "Not connected to WiFi"

        binding.pcAddress.setText(prefs.getString("pc_ip", ""))
        binding.pcPort.setText(prefs.getInt("pc_port", 6969).toString())

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Connect with IP")
            .setView(binding.root)
            .setPositiveButton("Connect", null) // Listener set below so the dialog stays open on invalid input
            .setNegativeButton("Cancel", null)
            .create()

        // Keep the fields and buttons visible above the keyboard
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val ip = binding.pcAddress.text?.toString()?.trim() ?: ""
                val port = binding.pcPort.text?.toString()?.trim()?.toIntOrNull()

                binding.pcAddressLayout.error = if (ip.matches(ipv4Regex)) null else "Invalid IP address"
                binding.pcPortLayout.error = if (port != null && port in 1..65535) null else "Invalid port"

                if (port != null && binding.pcAddressLayout.error == null && binding.pcPortLayout.error == null) {
                    prefs.edit().putString("pc_ip", ip).putInt("pc_port", port).apply()

                    qrscanner.stop()
                    Logger.log("MAIN", "Manual connection to $ip:$port")
                    Toast.makeText(this, "Connecting to $ip:$port...", Toast.LENGTH_SHORT).show()
                    connectionManager.connect(ip, port)
                    dialog.dismiss()
                }
            }
        }

        dialog.show()
    }
}