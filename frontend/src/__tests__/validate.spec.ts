import { describe, expect, it } from 'vitest'
import { fileExtension, validatePassword, validateUploadFile, UPLOAD_MAX_BYTES } from '@/utils/validate'

describe('上传与密码校验', () => {
  it('合法文件通过（大小写扩展名不敏感）', () => {
    expect(validateUploadFile({ name: '差旅制度.PDF', size: 1024 })).toBe('')
    expect(validateUploadFile({ name: '手册.docx', size: UPLOAD_MAX_BYTES })).toBe('')
    expect(validateUploadFile({ name: '说明.md', size: 10 })).toBe('')
  })

  it('不支持的类型、空文件、超限被拦截', () => {
    expect(validateUploadFile({ name: 'setup.exe', size: 1024 })).toContain('不支持')
    expect(validateUploadFile({ name: '无扩展名', size: 1024 })).toContain('不支持')
    expect(validateUploadFile({ name: 'a.txt', size: 0 })).toContain('为空')
    expect(validateUploadFile({ name: 'a.pdf', size: UPLOAD_MAX_BYTES + 1 })).toContain('20 MB')
  })

  it('fileExtension 与密码长度', () => {
    expect(fileExtension('a.b.Docx')).toBe('docx')
    expect(fileExtension('noext')).toBe('')
    expect(validatePassword('12345')).toContain('至少')
    expect(validatePassword('123456')).toBe('')
  })
})
