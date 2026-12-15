package com.openhwlab.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.openhwlab.BuildConfig
import com.openhwlab.R
import com.openhwlab.core.ExternalLinks
import com.openhwlab.core.MeshLabManager
import com.openhwlab.core.ThemeMode
import com.openhwlab.databinding.ActivityMeshNetworkBinding
import com.openhwlab.core.OhlLog
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Mesh Network Dashboard — professional UI for the mesh emergency network.
 *
 * Shows:
 *   - Connected peers with their capabilities (sensors, compute, NPU packs, storage, relay)
 *   - Pooled resources across the mesh (what's available from whom)
 *   - Per-peer resource breakdown
 *   - Sensor sharing opt-in toggle
 *   - Relay mode toggle
 *   - Room membership
 *   - Quick actions: ping a peer, query a sensor, join a room
 *
 * Everything is opt-in: no data is shared unless the user explicitly enables it.
 * Nothing is sent to Ptilo's servers (there are none).
 */
class MeshNetworkActivity : AppCompatActivity() {

    private lateinit var b: ActivityMeshNetworkBinding
    private val mesh by lazy { MeshLabManager }
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private var refreshTask: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        if (ThemeMode.isLight(this)) setTheme(R.style.Theme_OpenHardwareLab_Day)
        super.onCreate(savedInstanceState)
        b = ActivityMeshNetworkBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.meshDeviceId.text = "Device: ${mesh.deviceId}"
        b.meshNetworkName.text = mesh.deviceName

        b.btnMeshClose.setOnClickListener { finish() }

        // Remote compute toggle
        b.meshAllowCompute.isChecked = mesh.allowRemoteCompute(applicationContext)
        b.meshAllowCompute.setOnCheckedChangeListener { _, checked ->
            mesh.setAllowRemoteCompute(applicationContext, checked)
            updateStatus("Remote compute: ${if (checked) "allowed" else "disabled"}")
        }

        // Remote sensors toggle
        b.meshAllowSensors.isChecked = mesh.allowRemoteSensors(applicationContext)
        b.meshAllowSensors.setOnCheckedChangeListener { _, checked ->
            mesh.setAllowRemoteSensors(applicationContext, checked)
            updateStatus("Remote sensors: ${if (checked) "allowed" else "disabled"}")
        }

        // Prefer local only toggle
        b.meshPreferLocal.isChecked = mesh.preferLocalOnly(applicationContext)
        b.meshPreferLocal.setOnCheckedChangeListener { _, checked ->
            mesh.setPreferLocalOnly(applicationContext, checked)
            updateStatus("Local only: ${if (checked) "on" else "off"}")
        }

        // Relay mode toggle
        b.meshRelayMode.isChecked = mesh.isRelayMode(applicationContext)
        b.meshRelayMode.setOnCheckedChangeListener { _, checked ->
            mesh.setRelayMode(applicationContext, checked)
            updateStatus("Relay mode: ${if (checked) "volunteering" else "off"}")
        }

        // Quick actions
        b.btnMeshRefresh.setOnClickListener { refreshMesh() }
        b.btnMeshPingAll.setOnClickListener { pingAllPeers() }
        b.btnMeshJoinRoom.setOnClickListener { showJoinRoomDialog() }

        // Initial render
        refreshMesh()
        startPeriodicRefresh(5000L)
    }

    override fun onDestroy() {
        stopPeriodicRefresh()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- refresh & render

    private fun startPeriodicRefresh(intervalMs: Long) {
        stopPeriodicRefresh()
        refreshTask = object : Runnable {
            override fun run() {
                refreshMesh()
                ui.postDelayed(this, intervalMs)
            }
        }
        refreshTask?.let { ui.postDelayed(it, intervalMs) }
    }

    private fun stopPeriodicRefresh() {
        refreshTask?.let { ui.removeCallbacks(it) }
        refreshTask = null
    }

    private fun refreshMesh() {
        io.execute {
            val peers = mesh.peers()
            val rooms = mesh.myRooms()
            val pooled = mesh.pooledResources()
            val local = mesh.localResources()

            ui.post {
                b.meshPeerCount.text = "${peers.size} peer(s)"
                b.meshResourceCount.text = "${pooled.size} pooled type(s)"

                renderPeerList(peers)
                renderPooledResources(pooled)
                renderLocalResources(local)
                updateMeshStatus(peers)
            }
        }
    }

    private fun renderPeerList(peers: List<MeshLabManager.Peer>) {
        b.meshPeerContainer.removeAllViews()
        if (peers.isEmpty()) {
            val empty = TextView(this@MeshNetworkActivity).apply {
                text = "No peers discovered. Start mesh on another device nearby, or add a manual peer."
                setTextColor(ContextCompat.getColor(this@MeshNetworkActivity, R.color.text_dim))
                textSize = 12f
                setPadding(12, 8, 12, 8)
            }
            b.meshPeerContainer.addView(empty)
            return
        }
        for (p in peers) {
            b.meshPeerContainer.addView(peerCard(p))
        }
    }

    private fun peerCard(p: MeshLabManager.Peer): View {
        val root = LayoutInflater.from(this).inflate(R.layout.item_mesh_peer, b.meshPeerContainer, false)

        val tvName = root.findViewById<TextView>(R.id.meshPeerName)
        val tvId = root.findViewById<TextView>(R.id.meshPeerId)
        val tvHost = root.findViewById<TextView>(R.id.meshPeerHost)
        val tvStatus = root.findViewById<TextView>(R.id.meshPeerStatus)
        val tvSensors = root.findViewById<TextView>(R.id.meshPeerSensors)
        val tvModules = root.findViewById<TextView>(R.id.meshPeerModules)
        val tvResources = root.findViewById<TextView>(R.id.meshPeerResources)
        val btnPing = root.findViewById<Button>(R.id.meshBtnPing)
        val btnQuery = root.findViewById<Button>(R.id.meshBtnQuery)

        val age = System.currentTimeMillis() - p.lastSeen
        val fresh = age < 10_000
        tvName.text = p.name.ifEmpty { "Unknown" }
        tvId.text = p.deviceId.take(12)
        tvHost.text = "${p.host}:${p.port}"
        tvStatus.text = if (fresh) "online" else "stale"
        tvStatus.setTextColor(ContextCompat.getColor(this, if (fresh) R.color.ok else R.color.warn))

        val sensorList = p.sensors.take(3).joinToString(", ")
        tvSensors.text = if (sensorList.isNotEmpty()) "Sensors: $sensorList${if (p.sensors.size > 3) "…" else ""}" else "Sensors: none"
        tvModules.text = "Modules: ${p.modules.size}"
        tvResources.text = "Resources: ${p.resources.size}"

        val roomBadge = root.findViewById<TextView>(R.id.meshPeerRoom)
        val shared = mesh.myRooms().firstOrNull { r -> p.rooms.contains(r) }
        roomBadge.text = shared?.takeIf { it.isNotEmpty() } ?: "no shared room"
        roomBadge.setBackgroundColor(ContextCompat.getColor(this, if (shared != null) R.color.accent_dim else R.color.bg_card_2))

        btnPing.setOnClickListener {
            btnPing.isEnabled = false
            btnPing.text = "pinging…"
            io.execute {
                val ms = mesh.pingMs(p)
                ui.post {
                    btnPing.isEnabled = true
                    btnPing.text = "ping"
                    if (ms >= 0) {
                        Toast.makeText(this@MeshNetworkActivity, "${p.name}: ${ms} ms", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@MeshNetworkActivity, "${p.name}: unreachable", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        btnQuery.setOnClickListener {
            if (p.sensors.isEmpty()) {
                Toast.makeText(this@MeshNetworkActivity, "No sensors advertised by ${p.name}", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val sensor = p.sensors.first()
            val sensorId = mesh.localResources().firstOrNull { it.name == sensor }?.type?.toIntOrNull() ?: 0
            btnQuery.isEnabled = false
            btnQuery.text = "querying…"
            io.execute {
                val result = mesh.querySensor(p, sensorId, 0, this@MeshNetworkActivity)
                ui.post {
                    btnQuery.isEnabled = true
                    btnQuery.text = "query"
                    showSensorResult(p.name, result)
                }
            }
        }

        return root
    }

    private fun renderPooledResources(pooled: List<MeshLabManager.PooledResource>) {
        b.meshPooledContainer.removeAllViews()
        if (pooled.isEmpty()) {
            val empty = TextView(this@MeshNetworkActivity).apply {
                text = "No pooled resources. Peers need to share resources first."
                setTextColor(ContextCompat.getColor(this@MeshNetworkActivity, R.color.text_dim))
                textSize = 12f
                setPadding(12, 8, 12, 8)
            }
            b.meshPooledContainer.addView(empty)
            return
        }
        for (r in pooled) {
            b.meshPooledContainer.addView(pooledResourceCard(r))
        }
    }

    private fun pooledResourceCard(r: MeshLabManager.PooledResource): View {
        val root = LayoutInflater.from(this).inflate(R.layout.item_mesh_resource, b.meshPooledContainer, false)
        val tvType = root.findViewById<TextView>(R.id.meshResourceType)
        val tvName = root.findViewById<TextView>(R.id.meshResourceName)
        val tvProviders = root.findViewById<TextView>(R.id.meshResourceProviders)
        val tvAvailable = root.findViewById<TextView>(R.id.meshResourceAvailable)

        tvType.text = r.type.uppercase()
        tvName.text = r.name
        tvProviders.text = "${r.providerCount} provider(s): ${r.providers.take(3).joinToString(", "){ it.take(6) }}"
        tvAvailable.text = if (r.available) "available" else "unavailable"
        tvAvailable.setTextColor(ContextCompat.getColor(this, if (r.available) R.color.ok else R.color.warn))
        return root
    }

    private fun renderLocalResources(local: List<MeshLabManager.MeshResource>) {
        b.meshLocalContainer.removeAllViews()
        if (local.isEmpty()) {
            val empty = TextView(this@MeshNetworkActivity).apply {
                text = "No resources shared. Use 'Share Resource' to contribute."
                setTextColor(ContextCompat.getColor(this@MeshNetworkActivity, R.color.text_dim))
                textSize = 12f
                setPadding(12, 8, 12, 8)
            }
            b.meshLocalContainer.addView(empty)
            return
        }
        for (r in local) {
            b.meshLocalContainer.addView(localResourceCard(r))
        }
    }

    private fun localResourceCard(r: MeshLabManager.MeshResource): View {
        val root = LayoutInflater.from(this).inflate(R.layout.item_mesh_resource, b.meshLocalContainer, false)
        val tvType = root.findViewById<TextView>(R.id.meshResourceType)
        val tvName = root.findViewById<TextView>(R.id.meshResourceName)
        val tvProviders = root.findViewById<TextView>(R.id.meshResourceProviders)
        val tvAvailable = root.findViewById<TextView>(R.id.meshResourceAvailable)

        tvType.text = r.type.uppercase()
        tvName.text = r.name
        tvProviders.text = "local"
        tvAvailable.text = if (r.available) "shared" else "not shared"
        tvAvailable.setTextColor(ContextCompat.getColor(this, if (r.available) R.color.ok else R.color.warn))
        return root
    }

    private fun updateMeshStatus(peers: List<MeshLabManager.Peer>) {
        val online = peers.count { System.currentTimeMillis() - it.lastSeen < 10_000 }
        val totalResources = mesh.pooledResources().size
        b.meshStatus.text = "$online online • $totalResources resource types pooled"
        b.meshStatus.setTextColor(ContextCompat.getColor(this, if (online > 0) R.color.ok else R.color.text_dim))
    }

    private fun updateStatus(msg: String) {
        b.meshStatus.text = msg
    }

    // ---------------------------------------------------------------- actions

    private fun pingAllPeers() {
        val peers = mesh.peers()
        if (peers.isEmpty()) {
            Toast.makeText(this, "No peers to ping", Toast.LENGTH_SHORT).show()
            return
        }
        b.meshStatus.text = "Pinging ${peers.size} peer(s)…"
        io.execute {
            for (p in peers) {
                val ms = mesh.pingMs(p)
                ui.post {
                    Toast.makeText(this@MeshNetworkActivity, "${p.name}: ${if (ms >= 0) "$ms ms" else "unreachable"}", Toast.LENGTH_SHORT).show()
                }
            }
            ui.post { refreshMesh() }
        }
    }

    private fun showJoinRoomDialog() {
        val d = AlertDialog.Builder(this)
        d.setTitle("Join Mesh Room")
        val input = android.widget.EditText(this)
        input.hint = "room id (e.g. kitchen-lab)"
        input.setPadding(16, 16, 16, 16)
        d.setView(input)
        d.setPositiveButton("Join") { _, _ ->
            val id = input.text.toString().trim()
            if (id.isNotEmpty()) {
                mesh.joinRoom(id)
                Toast.makeText(this, "Joined room: $id", Toast.LENGTH_SHORT).show()
                refreshMesh()
            }
        }
        d.setNegativeButton("Cancel", null)
        d.show()
    }

    private fun showSensorResult(peerName: String, result: JSONObject) {
        val d = AlertDialog.Builder(this)
        d.setTitle("Sensor Result from $peerName")
        val tv = android.widget.TextView(this)
        tv.setPadding(16, 16, 16, 16)
        tv.textSize = 12f
        tv.text = result.toString(2)
        d.setView(tv)
        d.setPositiveButton("OK", null)
        d.show()
    }

    // ---------------------------------------------------------------- resource sharing dialog

    private fun showShareResourceDialog() {
        val d = AlertDialog.Builder(this)
        d.setTitle("Share Resource")
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(16, 16, 16, 16)

        val typeInput = android.widget.EditText(this)
        typeInput.hint = "type (e.g. accelerometer, npu_pack, storage)"
        val nameInput = android.widget.EditText(this)
        nameInput.hint = "name (e.g. LSM6DS3 Accel)"
        val descInput = android.widget.EditText(this)
        descInput.hint = "description"

        layout.addView(typeInput)
        layout.addView(nameInput)
        layout.addView(descInput)
        d.setView(layout)

        d.setPositiveButton("Share") { _, _ ->
            val type = typeInput.text.toString().trim()
            val name = nameInput.text.toString().trim()
            val desc = descInput.text.toString().trim()
            if (type.isNotEmpty() && name.isNotEmpty()) {
                mesh.shareResource(type, name, desc, true)
                refreshMesh()
                Toast.makeText(this, "Shared: $name", Toast.LENGTH_SHORT).show()
            }
        }
        d.setNegativeButton("Cancel", null)
        d.show()
    }

    // ----------------------------------------------------------------

    private companion object {
        fun start(ctx: Context) {
            ctx.startActivity(Intent(ctx, MeshNetworkActivity::class.java))
        }
    }
}
