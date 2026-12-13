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

    /**
     * 负控（本轮新增）：无状态 `SMBRuntimeException` 是 smbj 的**通用**运行期异常，
     * 消息里带业务状态名（或干脆是路径/参数/业务提示）时，连接明明是好的。
     *
     * 旧实现「除业务状态名外一律判断线」会把这些全部判成断线：一次业务失败就把唯一的
     * 连接 / 会话 / tree connect 关掉，下一次操作付完整的 connect + authenticate +
     * connectShare。这里逐条钉住「不断连」。
     */
    @Test
    fun businessStatusInRuntimeExceptionMessageIsNotConnectionError() {
        // 业务状态名只出现在消息里（没有 SMBApiException 类型）。
        assertFalse(SMBRuntimeException("STATUS_NO_SUCH_FILE: /书.epub").isSmbConnectionError())
        assertFalse(SMBRuntimeException("read failed: STATUS_OBJECT_PATH_NOT_FOUND").isSmbConnectionError())
        assertFalse(SMBRuntimeException("create: STATUS_OBJECT_NAME_COLLISION (同名)").isSmbConnectionError())
        assertFalse(SMBRuntimeException("STATUS_ACCESS_DENIED: 无权限").isSmbConnectionError())
        assertFalse(SMBRuntimeException("STATUS_NOT_SUPPORTED by server").isSmbConnectionError())
        // 业务状态名在消息里 + 外层再包一层：仍不能变成断线。
        assertFalse(SmbError("SMB 操作失败", SMBRuntimeException("STATUS_NO_SUCH_FILE: /书.epub")).isSmbConnectionError())
        assertFalse(IOException("外层", SMBRuntimeException("STATUS_OBJECT_PATH_NOT_FOUND")).isSmbConnectionError())
        // 认不出断线特征的运行期消息 = 不重连（白名单之外一律不断连）。
        assertFalse(SMBRuntimeException("Invalid path 'a\\b'").isSmbConnectionError())
        assertFalse(SMBRuntimeException("Share name (docs) cannot contain '\\' characters.").isSmbConnectionError())
        assertFalse(SMBRuntimeException("file is locked by another process").isSmbConnectionError())
        // smbj 自己的「编程错误」消息，也不是断线。
        assertFalse(SMBRuntimeException("This connection is already connected to nas.local").isSmbConnectionError())
    }

    /**
     * 正向对照：白名单每一条都对应 smbj 0.13.0 的真实抛点，漏一条就会留下
     * 「复用已死连接、之后每次调用都撞异常」的隐患。
     */
    @Test
    fun whitelistedRuntimeMessagesAreConnectionErrors() {
        // Connection / Transport
        assertTrue(SMBRuntimeException("Connection is not established").isSmbConnectionError())
        assertTrue(SMBRuntimeException("Transport is not connected").isSmbConnectionError())
        // 传输层对端关闭 / EOF
        assertTrue(SMBRuntimeException("Connection closed by server").isSmbConnectionError())
        assertTrue(SMBRuntimeException("EOF while reading packet").isSmbConnectionError())
        // 共享 / tree connect 已关（Share#checkOpen）
        assertTrue(SMBRuntimeException("DiskShare has already been closed").isSmbConnectionError())
        // 会话未认证 / 被登出
        assertTrue(SMBRuntimeException("Authentication failed for 'leo' using NTLM").isSmbConnectionError())
        assertTrue(SMBRuntimeException("Session << smb://nas >> logged off").isSmbConnectionError())
        // 状态名只写在消息里，但属于「会话已失效」那一类。
        assertTrue(SMBRuntimeException("STATUS_NETWORK_NAME_DELETED").isSmbConnectionError())
        assertTrue(SMBRuntimeException("STATUS_USER_SESSION_DELETED").isSmbConnectionError())
    }

    @Test
    fun unrelatedFailuresAreNotConnectionErrors() {
        // 本地写入确认失败 / 参数错误与连接无关，不能顺手把共享丢掉。
        assertFalse(IOException("写入未确认（回退直写后回读到半份/空内容）").isSmbConnectionError())
        assertFalse(IllegalStateException("bug").isSmbConnectionError())
        assertFalse(NullPointerException().isSmbConnectionError())
    }
}
