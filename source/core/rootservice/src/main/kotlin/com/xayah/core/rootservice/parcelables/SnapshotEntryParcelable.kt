package com.xayah.core.rootservice.parcelables

import android.os.Parcel
import android.os.Parcelable

/**
 * 跨 Root Service 传输的严格文件树条目。
 * mtime 使用 Unix epoch 秒；mode 只保存权限与特殊位（07777）。
 */
class SnapshotEntryParcelable() : Parcelable {
    var path: String = ""
    var type: Int = TYPE_FILE
    var size: Long = 0L
    var mtime: Long = 0L
    var mode: Int = 0
    var uid: Int = -1
    var gid: Int = -1
    var symlinkTarget: String? = null
    /** 文件内容 SHA-256（64 位小写十六进制）；FILE 必填。 */
    var contentSha256: String? = null
    var dev: Long = -1L
    var inode: Long = -1L

    constructor(
        path: String,
        type: Int,
        size: Long,
        mtime: Long,
        mode: Int,
        uid: Int,
        gid: Int,
        symlinkTarget: String? = null,
        contentSha256: String? = null,
        dev: Long = -1L,
        inode: Long = -1L,
    ) : this() {
        this.path = path
        this.type = type
        this.size = size
        this.mtime = mtime
        this.mode = mode
        this.uid = uid
        this.gid = gid
        this.symlinkTarget = symlinkTarget
        this.contentSha256 = contentSha256
        this.dev = dev
        this.inode = inode
    }

    constructor(parcel: Parcel) : this() {
        path = parcel.readString() ?: ""
        type = parcel.readInt()
        size = parcel.readLong()
        mtime = parcel.readLong()
        mode = parcel.readInt()
        uid = parcel.readInt()
        gid = parcel.readInt()
        symlinkTarget = parcel.readString()
        contentSha256 = parcel.readString()
        dev = parcel.readLong()
        inode = parcel.readLong()
    }

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeString(path)
        parcel.writeInt(type)
        parcel.writeLong(size)
        parcel.writeLong(mtime)
        parcel.writeInt(mode)
        parcel.writeInt(uid)
        parcel.writeInt(gid)
        parcel.writeString(symlinkTarget)
        parcel.writeString(contentSha256)
        parcel.writeLong(dev)
        parcel.writeLong(inode)
    }

    override fun describeContents(): Int = 0

    companion object {
        const val TYPE_FILE = 0
        const val TYPE_DIR = 1
        const val TYPE_SYMLINK = 2

        @JvmField
        val CREATOR: Parcelable.Creator<SnapshotEntryParcelable> = object : Parcelable.Creator<SnapshotEntryParcelable> {
            override fun createFromParcel(parcel: Parcel): SnapshotEntryParcelable = SnapshotEntryParcelable(parcel)
            override fun newArray(size: Int): Array<SnapshotEntryParcelable?> = arrayOfNulls(size)
        }
    }
}
