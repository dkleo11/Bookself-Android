package com.leo.bookself.services

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 上传新书用 `FILE_CREATE`，服务器「同名已存在」必须被识别成业务冲突而不是笼统的网络错误。
 * 这里直接构造 smbj 的状态异常链，验证 [isNameCollision] 的判据不会被别的 SMB 错误误触。
 */
class SmbUploadCollisionTest {

    private fun apiError(status: NtStatus): SMBApiException =
        SMBApiException(status.value, SMB2MessageCommandCode.SMB2_CREATE, null)

    @Test
    fun objectNameCollisionIsRecognizedThroughCauseChain() {
        val error = RuntimeException("上传失败", apiError(NtStatus.STATUS_OBJECT_NAME_COLLISION))
        assertTrue(error.isNameCollision())
    }

    @Test
    fun otherStatusesAreNotMistakenForConflict() {
        assertFalse(apiError(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND).isNameCollision())
        assertFalse(apiError(NtStatus.STATUS_ACCESS_DENIED).isNameCollision())
        assertFalse(Throwable("network down").isNameCollision())
    }

    /** 个别实现只在消息里带标准状态名：仍然识别，避免用户只看到「SMB 操作失败」。 */
    @Test
    fun collisionStatusInMessageIsAlsoRecognized() {
        val error = com.hierynomus.smbj.common.SMBRuntimeException(
            "STATUS_OBJECT_NAME_COLLISION (123)"
        )
        assertTrue(error.isNameCollision())
    }
}
