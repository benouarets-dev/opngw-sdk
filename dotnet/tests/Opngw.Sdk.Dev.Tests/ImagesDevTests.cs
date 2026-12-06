using System.Buffers.Binary;
using System.Text;

namespace Opngw.Sdk.Dev.Tests;

/// <summary>The dev runtime's low-fidelity images binding and its stream and media bindings
/// (python/tests/test_images.py, dev/images_test.go, dev/stream_test.go and the Java SDK's
/// ImagesDevTest and StreamMediaDevTest).</summary>
public sealed class ImagesDevTests
{
    /// <summary>A PNG's signature and IHDR (enough for the header readers).</summary>
    private static byte[] Png(int width, int height)
    {
        var b = new byte[33];
        new byte[] { 0x89, (byte)'P', (byte)'N', (byte)'G', (byte)'\r', (byte)'\n', 0x1a, (byte)'\n', 0, 0, 0, 0x0d }.CopyTo(b, 0);
        "IHDR"u8.CopyTo(b.AsSpan(12));
        BinaryPrimitives.WriteInt32BigEndian(b.AsSpan(16), width);
        BinaryPrimitives.WriteInt32BigEndian(b.AsSpan(20), height);
        return b;
    }

    private static byte[] Jpeg(int width, int height) =>
    [
        0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, (byte)'J', (byte)'F', (byte)'I', (byte)'F', 0x00, 0x01, 0x01, 0x00, 0x00, 0x01,
        0x00, 0x01, 0x00, 0x00, 0xff, 0xc0, 0x00, 0x11, 0x08,
        (byte)(height >> 8), (byte)height, (byte)(width >> 8), (byte)width, 3, 0, 0, 0,
    ];

    private static Dictionary<string, string> NoHeaders() => [];

    [Fact]
    public void Sniffs_headers()
    {
        Assert.Equal(new SniffedImage("image/png", 640, 480), DevImages.SniffImage(Png(640, 480)));
        Assert.Equal(new SniffedImage("image/jpeg", 300, 200), DevImages.SniffImage(Jpeg(300, 200)));
        byte[] gif = [(byte)'G', (byte)'I', (byte)'F', (byte)'8', (byte)'9', (byte)'a', 0x0a, 0, 0x05, 0, 0, 0, 0];
        Assert.Equal(new SniffedImage("image/gif", 10, 5), DevImages.SniffImage(gif));
        var webp = new byte[30];
        Encoding.Latin1.GetBytes("RIFF\0\0\0\0WEBPVP8X").CopyTo(webp, 0);
        new byte[] { 99, 0, 0, 49, 0, 0 }.CopyTo(webp, 24);
        Assert.Equal(new SniffedImage("image/webp", 100, 50), DevImages.SniffImage(webp));
        var lossy = new byte[30];
        Encoding.Latin1.GetBytes("RIFF\0\0\0\0WEBPVP8 ").CopyTo(lossy, 0);
        lossy[26] = 20;
        lossy[28] = 10;
        Assert.Equal(new SniffedImage("image/webp", 20, 10), DevImages.SniffImage(lossy));
        var svg = Encoding.UTF8.GetBytes("﻿ <?xml version=\"1.0\"?><svg xmlns=\"http://www.w3.org/2000/svg\"/>");
        Assert.Equal(new SniffedImage("image/svg+xml", 0, 0), DevImages.SniffImage(svg));
        Assert.Null(DevImages.SniffImage("hello"u8.ToArray()));
        Assert.Null(DevImages.SniffImage([0xff, 0xd8, 0, 0, 0, 0, 0, 0, 0, 0]));
    }

    [Fact]
    public void Multipart_parts()
    {
        var body = "--b\r\nContent-Disposition: form-data; name=\"options\"\r\n\r\n{}\r\n--b\r\nContent-Disposition: form-data; name=\"image\"\r\n\r\nxy\r\n--b--\r\n"u8.ToArray();
        var parts = DevImages.Multipart("multipart/form-data; boundary=\"b\"", body);
        Assert.Equal("{}"u8.ToArray(), parts["options"]);
        Assert.Equal("xy"u8.ToArray(), parts["image"]);
        var f = Assert.Throws<DevFailure>(() => DevImages.Multipart("application/json", body));
        Assert.Equal("images_9401", f.Code);
        var broken = Assert.Throws<DevFailure>(() => DevImages.Multipart("multipart/form-data; boundary=b", "--b\r\nno blank line--b--"u8.ToArray()));
        Assert.Equal(400, broken.Status);
    }

    [Fact]
    public async Task The_runtimes_binding()
    {
        await using var dev = await DevRuntime.StartAsync(new DevRuntimeOptions { Bindings = new Dictionary<string, DevBinding> { ["media"] = new(BindingKind.Images) } });
        using var env = dev.Env();
        var images = env.Images("media");
        Assert.Equal(new ImageInfo { Format = "image/png", FileSize = 33, Width = 8, Height = 4 }, await images.InfoAsync(Png(8, 4)));
        var svg = await images.InfoAsync("<svg/>"u8.ToArray());
        Assert.Equal("image/svg+xml", svg.Format);
        Assert.Null(svg.Width);
        var result = await images.Input(Png(8, 4)).Transform(new { width = 2 }).OutputAsync("image/png");
        Assert.Equal("image/png", result.ContentType);
        Assert.Equal(Png(8, 4), result.Bytes.ToArray());
        var conversion = await Assert.ThrowsAsync<ImagesException>(() => images.Input(Png(8, 4)).OutputAsync("avif"));
        Assert.Equal(9432, conversion.ImagesCode);
        Assert.Contains("needs opngw", conversion.Message, StringComparison.Ordinal);
        var notImage = await Assert.ThrowsAsync<ImagesException>(() => images.InfoAsync("nope"u8.ToArray()));
        Assert.Equal(9412, notImage.ImagesCode);
        Assert.Equal(404, (await dev.AnswerAsync("POST", "/v1/images/media/resize", NoHeaders(), [])).Status);
        Assert.Equal(405, (await dev.AnswerAsync("GET", "/v1/images/media/info", NoHeaders(), [])).Status);
        var jpg = await dev.AnswerAsync(
            "POST",
            "/v1/images/media/transform",
            new Dictionary<string, string> { ["content-type"] = "multipart/form-data; boundary=x" },
            "--x\r\nContent-Disposition: form-data; name=\"options\"\r\n\r\n{\"output\":{\"format\":\"JPG\"}}\r\n--x\r\nContent-Disposition: form-data; name=\"image\"\r\n\r\n"u8.ToArray());
        Assert.Equal(415, jpg.Status);
        Assert.Equal("images_9412", jpg.Headers["x-opngw-error"]);
    }

    [Fact]
    public async Task Stream_and_media_answer_unsupported_in_dev()
    {
        await using var dev = await DevRuntime.StartAsync(new DevRuntimeOptions
        {
            Bindings = new Dictionary<string, DevBinding> { ["STREAM"] = new(BindingKind.Stream), ["MEDIA"] = new(BindingKind.Media) },
        });
        using var env = dev.Env();
        Assert.Equal("""{"MEDIA":{"kind":"media"},"STREAM":{"kind":"stream"}}""", dev.BindingsJson());
        var s = await Assert.ThrowsAnyAsync<StreamException>(() => env.Stream("STREAM").Videos.ListAsync());
        Assert.Equal(501, s.StatusCode);
        Assert.Equal("InternalError", s.ErrorName);
        var m = await Assert.ThrowsAnyAsync<OpngwException>(() => env.Media("MEDIA").Input([1, 2, 3]).OutputAsync());
        Assert.Equal(501, m.Status);
        Assert.Equal("unsupported_in_dev", m.Code);
    }
}
