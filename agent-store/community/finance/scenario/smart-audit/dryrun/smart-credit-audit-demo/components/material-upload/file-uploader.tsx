'use client';

import { useState, useRef } from 'react';
import { Upload, X, Eye } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { cn } from '@/lib/utils';

export interface UploadedFile {
  id: string;
  file: File;
  name: string;
  size: number;
  type: string;
  preview?: string;
  status: 'uploading' | 'success' | 'error';
  progress: number;
  url?: string;
}

interface FileUploaderProps {
  onFilesChange: (files: UploadedFile[]) => void;
  maxFiles?: number;
  maxSize?: number; // in MB
  acceptedTypes?: string[];
  className?: string;
}

export function FileUploader({
  onFilesChange,
  maxFiles = 10,
  maxSize = 10,
  acceptedTypes = ['image/jpeg', 'image/png', 'application/pdf'],
  className,
}: FileUploaderProps) {
  const [files, setFiles] = useState<UploadedFile[]>([]);
  const [dragActive, setDragActive] = useState(false);
  const fileInputRef = useRef<HTMLInputElement>(null);

  const handleDrag = (e: React.DragEvent) => {
    e.preventDefault();
    e.stopPropagation();
    if (e.type === 'dragenter' || e.type === 'dragover') {
      setDragActive(true);
    } else if (e.type === 'dragleave') {
      setDragActive(false);
    }
  };

  const handleDrop = (e: React.DragEvent) => {
    e.preventDefault();
    e.stopPropagation();
    setDragActive(false);

    if (e.dataTransfer.files && e.dataTransfer.files.length > 0) {
      handleFiles(Array.from(e.dataTransfer.files));
    }
  };

  const handleChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    if (e.target.files && e.target.files.length > 0) {
      handleFiles(Array.from(e.target.files));
    }
  };

  const handleFiles = (newFiles: File[]) => {
    // 验证文件数量
    if (files.length + newFiles.length > maxFiles) {
      alert(`最多只能上传 ${maxFiles} 个文件`);
      return;
    }

    // 验证文件类型和大小
    const validFiles = newFiles.filter((file) => {
      if (!acceptedTypes.includes(file.type)) {
        alert(`文件 ${file.name} 格式不支持`);
        return false;
      }
      if (file.size > maxSize * 1024 * 1024) {
        alert(`文件 ${file.name} 超过 ${maxSize}MB 限制`);
        return false;
      }
      return true;
    });

    // 创建上传文件对象
    const uploadedFiles: UploadedFile[] = validFiles.map((file) => ({
      id: `${Date.now()}-${Math.random().toString(36).substr(2, 9)}`,
      file,
      name: file.name,
      size: file.size,
      type: file.type,
      status: 'uploading',
      progress: 0,
    }));

    // 为图片生成预览
    uploadedFiles.forEach((uploadedFile) => {
      if (uploadedFile.type.startsWith('image/')) {
        const reader = new FileReader();
        reader.onload = (e) => {
          uploadedFile.preview = e.target?.result as string;
          setFiles((prev) => [...prev]);
        };
        reader.readAsDataURL(uploadedFile.file);
      }
    });

    const newFileList = [...files, ...uploadedFiles];
    setFiles(newFileList);
    onFilesChange(newFileList);

    // 模拟上传进度
    uploadedFiles.forEach((uploadedFile) => {
      simulateUpload(uploadedFile);
    });
  };

  const simulateUpload = (uploadedFile: UploadedFile) => {
    // 模拟上传进度
    let progress = 0;
    const interval = setInterval(() => {
      progress += 10;
      setFiles((prev) =>
        prev.map((f) =>
          f.id === uploadedFile.id ? { ...f, progress } : f
        )
      );

      if (progress >= 100) {
        clearInterval(interval);
        setFiles((prev) =>
          prev.map((f) =>
            f.id === uploadedFile.id ? { ...f, status: 'success', progress: 100 } : f
          )
        );
        // 通知父组件更新
        onFilesChange(files.map((f) =>
          f.id === uploadedFile.id ? { ...f, status: 'success', progress: 100 } : f
        ));
      }
    }, 200);
  };

  const handleRemove = (fileId: string) => {
    const newFiles = files.filter((f) => f.id !== fileId);
    setFiles(newFiles);
    onFilesChange(newFiles);
  };

  const handlePreview = (file: UploadedFile) => {
    if (file.preview) {
      window.open(file.preview, '_blank');
    }
  };

  const formatFileSize = (bytes: number) => {
    if (bytes === 0) return '0 Bytes';
    const k = 1024;
    const sizes = ['Bytes', 'KB', 'MB', 'GB'];
    const i = Math.floor(Math.log(bytes) / Math.log(k));
    return Math.round(bytes / Math.pow(k, i) * 100) / 100 + ' ' + sizes[i];
  };

  return (
    <div className={cn('w-full', className)} role="region" aria-label="上传材料">
      {/* 上传区域 */}
      {files.length === 0 ? (
        <div
          className={cn(
            'border-2 border-dashed rounded-lg p-8 text-center cursor-pointer transition-colors',
            dragActive
              ? 'border-blue-500 bg-blue-50'
              : 'border-gray-300 hover:border-gray-400'
          )}
          onDragEnter={handleDrag}
          onDragLeave={handleDrag}
          onDragOver={handleDrag}
          onDrop={handleDrop}
          onClick={() => fileInputRef.current?.click()}
        >
          <Upload className="w-12 h-12 mx-auto mb-4 text-gray-400" />
          <p className="text-lg text-gray-700 mb-2">点击或拖拽文件到此处上传</p>
          <p className="text-sm text-gray-500">
            支持格式: JPG、PNG、PDF &nbsp; 单文件≤{maxSize}MB
          </p>
          <input
            ref={fileInputRef}
            type="file"
            multiple
            accept={acceptedTypes.join(',')}
            onChange={handleChange}
            className="hidden"
          />
        </div>
      ) : (
        <div>
          {/* 文件列表 */}
          <div className="grid grid-cols-2 md:grid-cols-4 gap-4 mb-4">
            {files.map((file) => (
              <div
                key={file.id}
                className="border rounded-lg p-3 relative group hover:shadow-md transition-shadow"
              >
                {/* 预览缩略图 */}
                {file.preview ? (
                  <div className="aspect-video bg-gray-100 rounded mb-2 overflow-hidden">
                    <img
                      src={file.preview}
                      alt={file.name}
                      className="w-full h-full object-cover"
                    />
                  </div>
                ) : (
                  <div className="aspect-video bg-gray-100 rounded mb-2 flex items-center justify-center">
                    <Upload className="w-8 h-8 text-gray-400" />
                  </div>
                )}

                {/* 文件名 */}
                <p className="text-sm font-medium text-gray-900 truncate mb-1">
                  {file.name}
                </p>

                {/* 文件大小 */}
                <p className="text-xs text-gray-500">{formatFileSize(file.size)}</p>

                {/* 上传状态 */}
                {file.status === 'uploading' && (
                  <div className="mt-2">
                    <div className="flex items-center justify-between text-xs text-gray-600 mb-1">
                      <span>上传中</span>
                      <span>{file.progress}%</span>
                    </div>
                    <div className="w-full bg-gray-200 rounded-full h-1.5">
                      <div
                        className="bg-blue-600 h-1.5 rounded-full transition-all"
                        style={{ width: `${file.progress}%` }}
                      />
                    </div>
                  </div>
                )}

                {file.status === 'success' && (
                  <div className="mt-2">
                    <span className="text-xs text-green-600 flex items-center">
                      <span className="mr-1">✓</span>
                      已上传
                    </span>
                  </div>
                )}

                {/* 操作按钮 */}
                {file.status === 'success' && (
                  <div className="absolute top-2 right-2 flex gap-1 opacity-0 group-hover:opacity-100 transition-opacity">
                    {file.preview && (
                      <Button
                        size="sm"
                        variant="secondary"
                        className="h-7 w-7 p-0"
                        onClick={() => handlePreview(file)}
                      >
                        <Eye className="w-4 h-4" />
                      </Button>
                    )}
                    <Button
                      size="sm"
                      variant="destructive"
                      className="h-7 w-7 p-0"
                      onClick={() => handleRemove(file.id)}
                    >
                      <X className="w-4 h-4" />
                    </Button>
                  </div>
                )}
              </div>
            ))}

            {/* 添加更多按钮 */}
            {files.length < maxFiles && (
              <div
                className="border-2 border-dashed border-gray-300 rounded-lg p-3 cursor-pointer hover:border-gray-400 transition-colors flex flex-col items-center justify-center aspect-video"
                onClick={() => fileInputRef.current?.click()}
              >
                <Upload className="w-8 h-8 text-gray-400 mb-2" />
                <span className="text-sm text-gray-600">点击添加</span>
              </div>
            )}
          </div>

          <input
            ref={fileInputRef}
            type="file"
            multiple
            accept={acceptedTypes.join(',')}
            onChange={handleChange}
            className="hidden"
          />

          {/* 提示信息 */}
          <p className="text-sm text-gray-500 flex items-center gap-1">
            <span>💡</span>
            提示: 请确保照片清晰，无反光、无遮挡
          </p>
        </div>
      )}
    </div>
  );
}
