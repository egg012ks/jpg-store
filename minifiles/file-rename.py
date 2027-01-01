#!/usr/bin/env python3
"""
重命名当前目录下除HTML、Markdown、Java源码文件外的所有文件
保留原扩展名（仅最后一段，如 .txt / .png / .gz）
"""

import os
import string
import random
from pathlib import Path

def generate_random_name(extension=""):
    """生成随机文件名，并附加扩展名"""
    chars = string.ascii_letters + string.digits
    name = ''.join(random.choices(chars, k=10))
    return name + extension

def should_skip_file(filename):
    """判断是否应该跳过该文件（不重命名）"""
    keep_extensions = {'.html', '.htm', '.md', '.markdown', '.java'}
    ext = os.path.splitext(filename)[1].lower()
    return ext in keep_extensions

def rename_files():
    """重命名当前目录下的文件"""
    current_dir = Path.cwd()
    renamed_count = 0
    skipped_count = 0

    print(f"当前目录: {current_dir}\n")

    for item in current_dir.iterdir():
        # 跳过目录
        if not item.is_file():
            continue

        # 跳过隐藏文件
        if item.name.startswith('.'):
            print(f"[跳过] 隐藏文件: {item.name}")
            skipped_count += 1
            continue

        # 跳过需要保留的文件类型
        if should_skip_file(item.name):
            print(f"[跳过] 保留文件: {item.name}")
            skipped_count += 1
            continue

        # 方案A：只保留最后一段扩展名
        ext = item.suffix
        new_name = generate_random_name(ext)

        # 防止重名
        new_path = current_dir / new_name
        while new_path.exists():
            new_name = generate_random_name(ext)
            new_path = current_dir / new_name

        # 执行重命名
        try:
            old_name = item.name
            item.rename(new_path)
            print(f"[重命名] {old_name} -> {new_name}")
            renamed_count += 1
        except Exception as e:
            print(f"[错误] 无法重命名 {item.name}: {e}")

    print(f"\n完成！重命名了 {renamed_count} 个文件，跳过了 {skipped_count} 个文件。")

if __name__ == "__main__":
    print("⚠️  警告：此脚本将重命名当前目录下的文件！")
    print("保留的文件类型: .html, .htm, .md, .markdown, .java")
    print("其他文件将保留原扩展名（仅最后一段）并重命名为随机名\n")

    confirm = input("是否继续？(输入 y 继续，其他退出): ")
    if confirm.lower() != 'y':
        print("已取消操作。")
        exit(0)

    rename_files()
