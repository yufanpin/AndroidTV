// migu-lnss 命令行入口：把库包启动成一个独立 HTTP 服务。
//
// 之所以单独一层：Go 的 package main 无法被 gomobile 绑定，逻辑必须待在可导入的
// package migu 里；同一份代码因此既能编出服务端二进制，也能编成 Android AAR。
package main

import migu "migu-lnss"

func main() {
	migu.Serve()
}
