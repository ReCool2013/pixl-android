package com.pixl.manager.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.pixl.manager.R
import com.pixl.manager.ble.ScanDevice

class DeviceAdapter(
    private val onItemClick: (ScanDevice) -> Unit
) : RecyclerView.Adapter<DeviceAdapter.DeviceViewHolder>() {

    private val devices = mutableListOf<ScanDevice>()

    fun submitList(newDevices: List<ScanDevice>) {
        devices.clear()
        devices.addAll(newDevices)
        notifyDataSetChanged()
    }

    fun addDevice(device: ScanDevice) {
        val existing = devices.indexOfFirst { it.deviceId == device.deviceId }
        if (existing >= 0) {
            devices[existing] = device
            notifyItemChanged(existing)
        } else {
            devices.add(device)
            notifyItemInserted(devices.size - 1)
        }
    }

    fun clear() {
        devices.clear()
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DeviceViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_device, parent, false)
        return DeviceViewHolder(view)
    }

    override fun onBindViewHolder(holder: DeviceViewHolder, position: Int) {
        val device = devices[position]
        holder.bind(device)
    }

    override fun getItemCount(): Int = devices.size

    inner class DeviceViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val deviceName: TextView = itemView.findViewById(R.id.deviceName)
        private val deviceAddr: TextView = itemView.findViewById(R.id.deviceAddr)
        private val deviceRssi: TextView = itemView.findViewById(R.id.deviceRssi)

        fun bind(device: ScanDevice) {
            deviceName.text = device.name
            deviceAddr.text = device.deviceId
            deviceRssi.text = itemView.context.getString(R.string.scan_rssi, device.rssi)

            itemView.setOnClickListener {
                onItemClick(device)
            }
        }
    }
}
