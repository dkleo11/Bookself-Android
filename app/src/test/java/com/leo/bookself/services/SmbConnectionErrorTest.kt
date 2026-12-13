package com.leo.bookself.services

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.common.SMBRuntimeException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException

/**
 * P1-4 回归：`isConnectionError` 只能认**传输层**，不能把 SMB 业务状态当成断线。
 *
 * 历史实现按类名匹配 `SMBApi`，于是 `STATUS_OBJECT_NAME_NOT_FOUND`（新书第一次同步 /
 * `home.json` 还没建 / 349 本里缺几本记录）、`STATUS_OBJECT_NAME_COLLISION`（导入撞名）、
 * `STATUS_ACCESS_DENIED` 全部命中 `disconnectInternal()`：一次「文件不存在」就把唯一的
 * 连接 / 会话 / tree connect 全部关掉，下一次操作要付完整的 connect + authenticate +
 * connectShare；`pullRecords` 逐本读记录时形成「读一本、断一次、重连一次」的抖动。
 *
 * 反向约束同样重要：真正的 socket 断开、会话被踢、tree connect 失效**必须**仍判为连接错误，
 * 否则本地缓存了已失效的 DiskShare，后续每次调用都撞 `SMBApiException` 而不重连。
 */
class SmbConnectionErrorTest {

    /** 与 smbj 一致：`getStatus()` 由 statusCode 还原，构造时传真实状态码即可。 */
    private fun api(status: NtStatus): SMBApiException = SMBApiException(
        status.value,
        SMB2MessageCommandCode.SMB2_CREATE,
        "服务器返回 $status",
        null,
    )

    @Test
    fun businessStatusIsNotConnectionError() {
        // 「文件不存在」是最常见的业务结果：新书首同步、缺记录、iOS 删过记录。
        assertFalse(api(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND).isSmbConnectionError())
        assertFalse(api(NtStatus.STATUS_NO_SUCH_FILE).isSmbConnectionError())
        assertFalse(api(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND).isSmbConnectionError())
        // 导入撞名、无权限同样是「连接好着，服务器在回答」。
        assertFalse(api(NtStatus.STATUS_OBJECT_NAME_COLLISION).isSmbConnectionError())
        assertFalse(api(NtStatus.STATUS_ACCESS_DENIED).isSmbConnectionError())
    }

    @Test
    fun businessStatusWrappedBySmbErrorIsStillNotConnectionError() {
        // withShare 会把异常包成 SmbError / 调用方可能再包一层：只看链上第一个状态类异常。
        val wrapped = SmbError("SMB 操作失败", api(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND))
        assertFalse(wrapped.isSmbConnectionError())
        assertFalse(IOException("外层", wrapped).isSmbConnectionError())
        assertFalse(SmbFileExistsError("/书.epub").isSmbConnectionError())
    }

    @Test
    fun sessionLostStatusesAreConnectionErrors() {
        assertTrue(api(NtStatus.STATUS_CONNECTION_RESET).isSmbConnectionError())
        assertTrue(api(NtStatus.STATUS_CONNECTION_DISCONNECTED).isSmbConnectionError())
        assertTrue(api(NtStatus.STATUS_NETWORK_NAME_DELETED).isSmbConnectionError())
        assertTrue(api(NtStatus.STATUS_USER_SESSION_DELETED).isSmbConnectionError())
        assertTrue(api(NtStatus.STATUS_NETWORK_SESSION_EXPIRED).isSmbConnectionError())
    }

    @Test
    fun transportFailuresAreConnectionErrors() {
        assertTrue(SocketException("Connection reset").isSmbConnectionError())
        assertTrue(SocketTimeoutException("Read timed out").isSmbConnectionError())
        assertTrue(EOFException("远程关闭").isSmbConnectionError())
        assertTrue(TransportException("transport closed").isSmbConnectionError())
        assertTrue(SMBRuntimeException("Connection is not established").isSmbConnectionError())
        assertTrue(SMBRuntimeException("DiskShare has already been closed").isSmbConnectionError())
        // 层层包裹的 socket 错误仍要认出来。
        assertTrue(IOException("SMB 读失败", SocketException("Broken pipe")).isSmbConnectionError())
        assertTrue(SmbError("SMB 操作失败", TransportException("closed")).isSmbConnectionError())
    }

    @Test
    fun statusCarriedOnlyInMessageIsJudgedByThatStatus() {
        // 个别服务器/传输层不抛 SMBApiException，只把状态写进消息（isNameCollision 同款兜底）。
        assertFalse(SMBRuntimeException("STATUS_OBJECT_NAME_NOT_FOUND").isSmbConnectionError())
        assertFalse(SMBRuntimeException("failed: STATUS_OBJECT_NAME_COLLISION").isSmbConnectionError())
        assertFalse(SMBRuntimeException("STATUS_ACCESS_DENIED").isSmbConnectionError())
    }

    @Test
    fun unrelatedFailuresAreNotConnectionErrors() {
        // 本地写入确认失败 / 参数错误与连接无关，不能顺手把共享丢掉。
        assertFalse(IOException("写入未确认（回退直写后回读到半份/空内容）").isSmbConnectionError())
        assertFalse(IllegalStateException("bug").isSmbConnectionError())
        assertFalse(NullPointerException().isSmbConnectionError())
    }
}
