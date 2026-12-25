/** 上传校验（与后端约束对齐）：类型白名单 + 大小上限。 */

export const UPLOAD_MAX_BYTES = 20 * 1024 * 1024
export const UPLOAD_EXTENSIONS = ['pdf', 'docx', 'md', 'markdown', 'txt'] as const

export function fileExtension(name: string): string {
  const idx = name.lastIndexOf('.')
  return idx === -1 ? '' : name.slice(idx + 1).toLowerCase()
}

/** 返回错误文案；通过返回空字符串。 */
export function validateUploadFile(file: { name: string; size: number }): string {
  const ext = fileExtension(file.name)
  if (!(UPLOAD_EXTENSIONS as readonly string[]).includes(ext)) {
    return `不支持的文件类型「.${ext || '无扩展名'}」，仅支持 PDF、Word（.docx）、Markdown、纯文本`
  }
  if (file.size === 0) return '文件为空，请重新选择'
  if (file.size > UPLOAD_MAX_BYTES) return '文件超过 20 MB 上限，请拆分后上传'
  return ''
}

export function validatePassword(password: string): string {
  if (password.length < 6) return '密码至少 6 个字符'
  if (password.length > 64) return '密码不超过 64 个字符'
  return ''
}
