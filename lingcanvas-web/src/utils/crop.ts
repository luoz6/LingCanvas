export const ratios = ['1:1', '4:3', '3:4', '16:9', '9:16'] as const
export type CropRatio = typeof ratios[number]

export function centeredCrop(width: number, height: number, ratio: CropRatio) {
  const [x,y] = ratio.split(':').map(Number)
  const unit = Math.floor(Math.min(width / x, height / y))
  if (unit < 1) throw new Error('图片过小')
  const w = unit*x
  const h = unit*y
  return { left: Math.floor((width-w)/2), top: Math.floor((height-h)/2), w, h }
}

export async function cropPng(source: Blob, ratio: CropRatio): Promise<Blob> {
  const image = await createImageBitmap(source)
  try {
    const { left, top, w, h } = centeredCrop(image.width,image.height,ratio)
    const canvas = document.createElement('canvas')
    canvas.width = w
    canvas.height = h
    const ctx = canvas.getContext('2d')
    if (!ctx) throw new Error('无法创建画布')
    ctx.drawImage(image,left,top,w,h,0,0,w,h)
    return await new Promise<Blob>((resolve,reject) =>
      canvas.toBlob(blob => blob ? resolve(blob) : reject(new Error('导出失败')), 'image/png'))
  } finally {
    image.close()
  }
}
