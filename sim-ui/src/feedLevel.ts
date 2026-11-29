/** 事件分级：hot=突发（红）、warn=需注意（黄）、info=日常。 */
const HOT = /揪回|被抓|被骂|被问话|吼：|堵了|故障|断料|停线|缺勤|调去|赶紧|饿死/
const WARN = /摸鱼|装忙|抽烟|上厕所|去厕所|蹭烟|调岗|催/

export type FeedLevel = 'hot' | 'warn' | 'info'

export function levelOf(text: string): FeedLevel {
  if (HOT.test(text)) return 'hot'
  if (WARN.test(text)) return 'warn'
  return 'info'
}
